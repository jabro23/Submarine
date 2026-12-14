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
import app.submarine.net.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable fun CallScreen(call: CallState,peer: Peer?,controller: CallController,recordingEnabled:Boolean,videoEnabled:Boolean,openDiskSignIn:(()->Unit)?=null,avatar: @Composable ()->Unit) {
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
        val observer=LifecycleEventObserver { _,event -> if(event==Lifecycle.Event.ON_STOP) controller.stopCamera() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); controller.stopCamera() }
    }
    val showingVideo=call.phase==CallPhase.ACTIVE && (call.localVideo || call.remoteVideo)
    var now by remember { mutableLongStateOf(android.os.SystemClock.elapsedRealtime()) }
    LaunchedEffect(call.phase) { while(call.phase == CallPhase.ACTIVE) { now = android.os.SystemClock.elapsedRealtime(); delay(1000) } }
    var closing by remember(call.id) { mutableStateOf(false) }
    val closeScope = rememberCoroutineScope()
    val fade by androidx.compose.animation.core.animateFloatAsState(if(closing) 0f else 1f,androidx.compose.animation.core.tween(300),label = "callClose")
    fun closeAnimated() { if(!closing) { closing = true; closeScope.launch { delay(300); controller.dismiss() } } }
    LaunchedEffect(call.id,call.phase,call.turnFailure) { if(call.phase == CallPhase.ENDED && !call.turnFailure) { delay(3000); closeAnimated() } }
    Dialog(onDismissRequest = { if(call.phase == CallPhase.ENDED) closeAnimated() },properties = DialogProperties(usePlatformDefaultWidth = false,decorFitsSystemWindows = false)) {
        SettingsFeedbackHost(noticeModifier=Modifier.statusBarsPadding()) {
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
                window.isStatusBarContrastEnforced=false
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
        Surface(Modifier.fillMaxSize().graphicsLayer { alpha = fade; scaleX = 0.97f+fade*0.03f; scaleY = scaleX }) {
            SharedTransitionLayout {
            AnimatedContent(showingVideo,transitionSpec={fadeIn() togetherWith fadeOut()},label="videoMode") { video ->
            val pingModifier=Modifier.sharedBounds(rememberSharedContentState("callPing"),this)
            if(call.turnFailure) {
                val reveal = remember(call.id) { androidx.compose.animation.core.MutableTransitionState(false).apply { targetState = true } }
                androidx.compose.animation.AnimatedVisibility(visibleState = reveal, enter = fadeIn() + slideInVertically { it / 24 }) {
                    TurnRecoveryScreen(call,peer?.displayName.orEmpty(),::closeAnimated,{ controller.start(call.peer,call.videoRequest) })
                }
            } else if(video) {
                var lastVideo by remember(call.id) { mutableStateOf(call) }
                SideEffect { if(showingVideo) lastVideo=call }
                VideoCallScreen(if(showingVideo) call else lastVideo,controller,::enableCamera,{inviting=true},pingModifier,avatar)
            } else
            Column(Modifier.fillMaxSize().systemBarsPadding().padding(28.dp),horizontalAlignment = Alignment.CenterHorizontally,verticalArrangement = Arrangement.spacedBy(22.dp)) {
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
                Spacer(Modifier.weight(1f))
                if(call.member!=null) {
                    Row(horizontalArrangement=Arrangement.spacedBy(12.dp),verticalAlignment=Alignment.CenterVertically) {
                        listOf("Вы",peer?.displayName ?: "Собеседник",call.member.name).forEach { name ->
                            Column(Modifier.weight(1f),horizontalAlignment=Alignment.CenterHorizontally) {
                                val person=when(name) {
                                    peer?.displayName -> peer
                                    call.member.name -> controller.contacts.find { it.id==call.member.id }
                                    else -> null
                                }
                                app.submarine.Avatar(name,size=48.dp,photo=person?.avatar.orEmpty())
                                Text(name,maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis,style=MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                } else Box(Modifier.size(100.dp),contentAlignment = Alignment.Center) {
                    CallSonar(call,controller)
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceVariant,LocalAvatarShape.current),contentAlignment = Alignment.Center) {
                        val survivor=call.continuingWith
                        if (survivor == null) avatar() else app.submarine.Avatar(survivor.name,size=84.dp,
                            photo=controller.contacts.find { it.id==survivor.id }?.avatar.orEmpty())
                    }
                }
                Text(if(call.member!=null) stringResource(LocalizedStrings.ui_group_call) else call.continuingWith?.name ?: peer?.displayName ?: "Собеседник",Modifier.nickShimmer(peer?.id?.takeIf {call.member==null}),color=nickColor(peer?.id?.takeIf {call.member==null}),style = MaterialTheme.typography.headlineMedium)
                val detail=if(call.phase == CallPhase.PERMISSION && micGranted && !call.awaitingVk)
                    stringResource(LocalizedStrings.ui_preparing_the_connection)
                else call.detail.replace(Regex("""(\d+)\s+(секунд[ау]?|seconds?)\b""",RegexOption.IGNORE_CASE),"$1\u00A0$2")
                AnimatedContent(detail to (call.awaitingVk && attempt==null),contentAlignment=Alignment.Center,
                    transitionSpec={ fadeIn() togetherWith fadeOut() },label="Call progress") { (text,showNotice) ->
                    if(showNotice) {
                        Surface(shape=RoundedCornerShape(18.dp),color=MaterialTheme.colorScheme.surfaceContainerHigh) {
                            Text(text,Modifier.padding(horizontal=16.dp,vertical=12.dp),textAlign=TextAlign.Center,
                                style=MaterialTheme.typography.bodyMedium.copy(lineBreak=androidx.compose.ui.text.style.LineBreak.Paragraph))
                        }
                    } else Text(text,style=MaterialTheme.typography.bodyMedium,textAlign=TextAlign.Center)
                }
                androidx.compose.animation.AnimatedVisibility(call.phase==CallPhase.ACTIVE,
                    enter=expandVertically(animationSpec=androidx.compose.animation.core.tween(340),expandFrom=Alignment.Top)+fadeIn(),
                    exit=shrinkVertically(animationSpec=androidx.compose.animation.core.tween(260),shrinkTowards=Alignment.Top)+fadeOut()) {
                    Column(horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(22.dp)) {
                    val seconds = ((now-call.connectedAt)/1000).coerceAtLeast(0)
                    Text("%02d:%02d".format(seconds/60,seconds%60),style = MaterialTheme.typography.headlineLarge)
                    Row(pingModifier.align(Alignment.CenterHorizontally),horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically) {
                        CallRouteIcon(call.viaRelay,16.dp)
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
                Spacer(Modifier.weight(1f))
                if(call.phase == CallPhase.INCOMING) Button(onClick = controller::accept,modifier = Modifier.fillMaxWidth(0.78f).widthIn(max = 320.dp)) { Icon(Icons.Outlined.Call,null); Spacer(Modifier.width(8.dp)); Text(stringResource(LocalizedStrings.ui_answer_2)) }
                if(call.phase == CallPhase.ENDED) Button(onClick = ::closeAnimated) { Text(stringResource(LocalizedStrings.ui_close)) }
                else Button(onClick = controller::end,colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD95060)),modifier = Modifier.fillMaxWidth(0.78f).widthIn(max = 320.dp)) { Icon(Icons.Outlined.CallEnd,null); Spacer(Modifier.width(8.dp)); Text(if(call.phase == CallPhase.INCOMING) stringResource(LocalizedStrings.ui_reject) else stringResource(LocalizedStrings.ui_complete)) }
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
