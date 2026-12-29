package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import android.Manifest
import android.content.pm.PackageManager
import app.submarine.data.AudioBytes
import app.submarine.data.VoiceWaveform
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.semantics.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.runtime.saveable.rememberSaveable
import android.graphics.SurfaceTexture
import kotlin.math.abs
import kotlin.math.roundToInt
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.*
import androidx.core.content.ContextCompat
import androidx.lifecycle.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.submarine.core.Attachment
import app.submarine.data.Repository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import java.io.File

@Composable internal fun AudioAttachment(repo:Repository,author:String,file:Attachment,onDiscard:(()->Unit)?=null,modifier:Modifier=Modifier,prepareWaveform:Boolean=true)=key(author,file.id) {
    val context=LocalContext.current.applicationContext
    val chat=LocalAudioChat.current
    val active=SharedAudio.author==author && SharedAudio.fileId==file.id
    val settings=repo.state.collectAsState()
    val showPlayhead by remember(settings) { derivedStateOf { settings.value.showAudioPlayhead } }
    val playing=active && SharedAudio.playing
    val ready=active && SharedAudio.ready
    val duration=if(ready) SharedAudio.duration else 0
    val position=if(active) SharedAudio.position else 0
    val error=active && SharedAudio.failed
    if(onDiscard!=null) DisposableEffect(author,file.id) { onDispose { if(SharedAudio.author==author && SharedAudio.fileId==file.id) SharedAudio.close() } }
    val initialWave=remember(repo,file.sha256) {repo.attachmentCache.peekWaveform(file.sha256)?.let(VoiceWaveform::unpack)}
    val mediaWork=LocalHistoryMediaWork.current
    val waveform by produceState<VoiceWaveform?>(initialWave,repo,author,file.sha256,prepareWaveform) {
        if(!prepareWaveform || value!=null) return@produceState
        try {
            value=VoiceWaveform.load(file.sha256,repo.attachmentCache,awaitIdle={ mediaWork?.awaitIdle() }) {
                repo.attachmentBytes(author,file)
            }
        } catch(e:CancellationException){throw e} catch(_:Exception){ /* Keep the seekable baseline. */ }
    }
    val total=if(duration>0) duration else waveform?.durationMs ?: 0
    val isDraft=onDiscard!=null
    val compactVoice = !isDraft && file.mime == "audio/x-submarine-voice"
    Surface(modifier=if(isDraft) modifier.cardBackdrop(28.dp) else modifier,shape=RoundedCornerShape(if(isDraft) 28.dp else 20.dp),color=when {
        compactVoice -> androidx.compose.ui.graphics.Color.Transparent
        isDraft -> frostedTint(MaterialTheme.colorScheme.surfaceContainerHigh)
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    },
        border=if(isDraft) androidx.compose.foundation.BorderStroke(1.dp,MaterialTheme.colorScheme.primary.copy(alpha=.35f)) else null,shadowElevation=if(isDraft) 6.dp else 0.dp) {
        Row(Modifier.widthIn(max=if(isDraft) 420.dp else if(compactVoice) 240.dp else 270.dp).padding(if(compactVoice) 0.dp else 6.dp),verticalAlignment=Alignment.CenterVertically) {
            val playbackButton: @Composable () -> Unit = {
                FilledTonalIconButton(modifier=if(compactVoice) Modifier.size(36.dp) else Modifier, colors=if(compactVoice) IconButtonDefaults.filledTonalIconButtonColors(containerColor=MaterialTheme.colorScheme.primary,contentColor=MaterialTheme.colorScheme.onPrimary) else IconButtonDefaults.filledTonalIconButtonColors(),enabled=!active || ready || error,onClick={SharedAudio.play(context,repo,author,file,chat.takeIf { onDiscard==null })}) {if(active && !ready && !error) CircularProgressIndicator(Modifier.size(32.dp),strokeWidth=2.dp)
                    Icon(if(playing) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,if(playing) stringResource(LocalizedStrings.ui_pause) else if(file.mime=="audio/x-submarine-voice") stringResource(LocalizedStrings.ui_listen_to_the_voice) else stringResource(LocalizedStrings.ui_reproduce))}
            }
            if (isDraft) playbackButton()
            Column(Modifier.weight(1f).padding(horizontal=6.dp)) {
                val playbackInfo: @Composable () -> Unit = {
                    if(error) Text(stringResource(LocalizedStrings.ui_i_was_unable_to_open_the_audio),style=MaterialTheme.typography.labelSmall)
                    else if(!compactVoice) Text("%d:%02d / %d:%02d".format(position/60000,position/1000%60,total/60000,total/1000%60),style=MaterialTheme.typography.labelSmall)
                }
                if (!compactVoice && !isDraft) {
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(end=4.dp)) {
                            Text(file.name,maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis,style=MaterialTheme.typography.labelLarge)
                            playbackInfo()
                        }
                        playbackButton()
                    }
                } else playbackInfo()
                val image=waveform
                val reveal=remember(file.id) {androidx.compose.animation.core.Animatable(if(initialWave==null) 0f else 1f)}
                LaunchedEffect(image) { if(image!=null) reveal.animateTo(1f,androidx.compose.animation.core.tween(230)) }
                Box(contentAlignment=Alignment.Center) {
                    val ink=MaterialTheme.colorScheme.primary
                    val playheadColor=MaterialTheme.colorScheme.onSurface
                    androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().height(24.dp).padding(horizontal=8.dp)) {
                        val step=size.width/VoiceWaveform.COLUMNS
                        val stroke=(step*.62f).coerceAtMost(4.dp.toPx())
                        val progress=if(total>0) position.toFloat()/total else 0f
                        for(i in 0 until VoiceWaveform.COLUMNS) {
                            val x=(i+.5f)*step
                            val actual=image?.levels?.get(i) ?: 0f
                            val level=.08f+(actual-.08f)*reveal.value
                            val half=(size.height-6.dp.toPx()-stroke).coerceAtLeast(0f)*level*0.5f
                            val alpha=if((i+.5f)/VoiceWaveform.COLUMNS<=progress) 1f else .3f+.18f*reveal.value
                            drawLine(ink.copy(alpha=alpha),
                                androidx.compose.ui.geometry.Offset(x,size.height/2-half),
                                androidx.compose.ui.geometry.Offset(x,size.height/2+half+.01f),
                                strokeWidth=stroke,cap=androidx.compose.ui.graphics.StrokeCap.Round)
                        }
                        if(showPlayhead && total>0) drawAudioPlayhead(progress,playheadColor)
                    }
                val clear=androidx.compose.ui.graphics.Color.Transparent
                Slider(modifier=Modifier.height(if(compactVoice) 36.dp else 48.dp),
                    colors=SliderDefaults.colors(thumbColor=clear,activeTrackColor=clear,inactiveTrackColor=clear,activeTickColor=clear,inactiveTickColor=clear,
                        disabledActiveTrackColor=clear,disabledInactiveTrackColor=clear,disabledActiveTickColor=clear,disabledInactiveTickColor=clear,disabledThumbColor=clear),
                    value=position.toFloat().coerceIn(0f,duration.coerceAtLeast(1).toFloat()),onValueChange={SharedAudio.seek(it.toInt())},
                    valueRange=0f..duration.coerceAtLeast(1).toFloat(),enabled=ready)
                }
            }
            if (compactVoice) playbackButton()
            if(onDiscard!=null) IconButton(onClick=onDiscard) {
                Icon(Icons.Outlined.Close,stringResource(LocalizedStrings.ui_remove_the_voice),Modifier.size(18.dp))
            }
        }
    }
}

private enum class RecordGesture { Tap, Switch, Cancel }

@Composable internal fun Modifier.composerActionFlash(enabled:Boolean,ink:Color,fillPanel:Boolean=false,
    presses:Flow<Unit>?=null):Modifier {
    val scope=rememberCoroutineScope()
    val flash=remember { Animatable(1f) }
    suspend fun replay() {
        flash.snapTo(0f)
        flash.animateTo(1f,tween(320,easing=androidx.compose.animation.core.LinearEasing))
    }
    if(presses!=null) LaunchedEffect(presses,enabled) {
        if(enabled) presses.collectLatest { replay() }
    }
    val input=if(presses!=null) Modifier else Modifier.pointerInput(enabled) {
        if(enabled) awaitEachGesture {
            awaitFirstDown(requireUnconsumed=false,pass=PointerEventPass.Initial)
            scope.launch { replay() }
        }
    }
    return then(input).drawWithContent {
        drawContent()
        val phase=flash.value
        val strength=minOf(phase/.22f,(1f-phase)/.78f)
        if(enabled && strength>0f) {
            if(fillPanel) drawRect(ink,alpha=.16f*strength) else {
                val radius=size.minDimension*(.20f+.26f*phase)
                drawCircle(Brush.radialGradient(listOf(ink.copy(alpha=.28f*strength),ink.copy(alpha=.13f*strength),Color.Transparent),
                    center=center,radius=radius),radius)
            }
        }
    }
}

@Composable internal fun VoiceRecordButton(
    repo:Repository,allowVoice:Boolean,allowCircle:Boolean,canSend:Boolean,send:()->Unit,
    attach:(Attachment)->Unit,extraWidth:Dp,inputHeight:Dp,sendCircle:(suspend (Attachment)->Unit)?=null,
    onVideoRecording:(Boolean)->Unit={},enabled:Boolean=true,canRecord:Boolean=true,floating:Boolean=false,
    allowRadio:Boolean=false,radioSelected:Boolean=false,focusText:()->Unit={},
    onModeChanged:(ComposerMode)->Unit={},visualEnabled:Boolean=enabled,
    onRecording:(Boolean)->Unit
) {
    val context=LocalContext.current
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    val view=androidx.compose.ui.platform.LocalView.current
    val recordingChange by rememberUpdatedState(onRecording)
    val videoRecordingChange by rememberUpdatedState(onVideoRecording)
    val latest by rememberUpdatedState(attach)
    val deliverCircle by rememberUpdatedState(sendCircle)
    val acceptsRecording by rememberUpdatedState(enabled && canRecord)
    val scope=rememberCoroutineScope()
    val keyboard=androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val cameras=remember(context,allowCircle) { if(allowCircle) videoCircleCameras(context) else emptyList() }
    val controls=remember { kotlinx.coroutines.flow.MutableStateFlow(VideoCircleControls()) }
    val selectedControls by controls.collectAsState()
    var videoStop by remember { mutableStateOf<CompletableDeferred<Boolean>?>(null) }
    var preferVideo by remember(repo) { mutableStateOf(repo.state.value.lastVideoMode) }
    val mediaSettings by repo.state.collectAsState()
    val porthole=mediaSettings.videoPorthole
    val holdVideo=mediaSettings.holdVideoCircle
    val switchOnTap by rememberUpdatedState(mediaSettings.tapSwitchRecordingMode)
    val modes=remember(allowVoice,allowCircle,allowRadio) { composerModes(allowVoice,allowCircle,allowRadio) }
    val preferred=if(preferVideo) ComposerMode.VIDEO else ComposerMode.VOICE
    val mode=if(allowRadio && radioSelected) ComposerMode.RADIO else preferred.takeIf { it in modes } ?: modes.firstOrNull() ?: ComposerMode.VOICE
    val video=mode==ComposerMode.VIDEO
    val radio=mode==ComposerMode.RADIO
    val canSwitch=enabled && canRecord && modes.size>1
    val sendLabel=if(radio) "Отправить радиограмму" else stringResource(LocalizedStrings.ui_send)
    val switchLabel=stringResource(LocalizedStrings.recording_switch_action)
    val recordLabel=if(radio) "Радиограмма" else stringResource(if(video) LocalizedStrings.ui_video_message else LocalizedStrings.ui_voice_message)
    var capture by remember { mutableStateOf<Job?>(null) }
    var started by remember {mutableLongStateOf(0L)}
    var seconds by remember {mutableIntStateOf(0)}
    var preview by remember { mutableStateOf<CompletableDeferred<SurfaceTexture>?>(null) }
    var reviewFile by remember { mutableStateOf<File?>(null) }
    var reviewDecision by remember { mutableStateOf<CompletableDeferred<Boolean>?>(null) }
    var showCamera by remember { mutableStateOf(false) }
    var flying by remember { mutableStateOf(false) }
    var recordControl by remember { mutableStateOf<Offset?>(null) }
    val videoAmplitude=remember { kotlinx.coroutines.flow.MutableStateFlow(0f) }
    fun switchMode() {
        val choice=nextComposerMode(modes,mode)
        if(choice!=ComposerMode.RADIO) {
            preferVideo=choice==ComposerMode.VIDEO
            val saved=preferVideo
            scope.launch { repo.lastVideoMode(saved) }
        }
        onModeChanged(choice)
        view.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
    }
    val tap by rememberUpdatedState {
        if(enabled && canSend) send()
        else if(switchOnTap && canSwitch) switchMode()
        else if(radio && acceptsRecording) focusText()
    }
    val request=rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        android.widget.Toast.makeText(context,if(it.values.all {granted->granted}) "Удерживайте кнопку для записи"
            else "Разрешите доступ к микрофону и камере для выбранного режима",android.widget.Toast.LENGTH_SHORT).show()
    }

    DisposableEffect(lifecycle) {
        val observer=LifecycleEventObserver { _,event -> if(event==Lifecycle.Event.ON_PAUSE) capture?.cancel() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); capture?.cancel() }
    }
    fun begin(released:CompletableDeferred<Boolean>) {
        if(capture?.isActive==true || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        val required=if(video) arrayOf(Manifest.permission.RECORD_AUDIO,Manifest.permission.CAMERA)
            else arrayOf(Manifest.permission.RECORD_AUDIO)
        val missing=required.filter { ContextCompat.checkSelfPermission(context,it)!=PackageManager.PERMISSION_GRANTED }
        if(missing.isNotEmpty()) { request.launch(missing.toTypedArray()); return }
        val capturingVideo=video
        capture=scope.launch {
            val file=File.createTempFile(if(video) "circle-" else "voice-",if(video) ".mp4" else ".m4a",context.cacheDir)
            val audio=context.getSystemService(AudioManager::class.java)
            val focus=AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()).build()
            try {
                seconds=0
                SharedAudio.recording(true)
                runCatching { audio?.requestAudioFocus(focus) }
                recordingChange(true)
                if(capturingVideo) {
                    videoRecordingChange(true)
                }
                suspend fun waitUntilRelease(stop:CompletableDeferred<Boolean>,limit:Int,recorder:MediaRecorder?=null,peaks:MutableList<Pair<Int,Int>>?=null):Boolean {
                    started=SystemClock.elapsedRealtime()
                    if(repo.state.value.voiceStartVibration) view.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                    while(true) {
                        val elapsed=(SystemClock.elapsedRealtime()-started).toInt()
                        seconds=elapsed/1000
                        recorder?.let { runCatching { it.maxAmplitude }.getOrNull()?.let { peak -> peaks?.add(elapsed to peak) } }
                        if(elapsed>=limit*1000) return true
                        val keep=withTimeoutOrNull(80) { stop.await() }
                        if(keep!=null) return keep && elapsed>=250
                    }
                }
                if(video) {
                    check(cameras.isNotEmpty()) { "Камера недоступна" }
                    keyboard?.hide()
                    val previous=mediaSettings.lastCircleCamera.takeIf { mediaSettings.rememberCircleCamera }
                    val rear=cameras.firstOrNull { !it.front }
                    val telephoto=previous=="telephoto" && mediaSettings.circleTelephoto && rear?.teleZoom!=null
                    controls.value=VideoCircleControls(
                        front=cameras.any { it.front } && (rear==null || previous !in listOf("rear","telephoto")),
                        telephoto=telephoto,zoom=if(telephoto) rear?.teleZoom ?: 1f else 1f)
                    val stop=if(holdVideo) released else CompletableDeferred<Boolean>()
                    videoStop=stop
                    val surfaceReady=CompletableDeferred<SurfaceTexture>()
                    preview=surfaceReady
                    flying=false
                    showCamera=true
                    val texture=withTimeout(3000) { surfaceReady.await() }
                    val rotation=when(view.display?.rotation) {
                        android.view.Surface.ROTATION_90 -> 90
                        android.view.Surface.ROTATION_180 -> 180
                        android.view.Surface.ROTATION_270 -> 270
                        else -> 0
                    }
                    val meter=videoAmplitude.takeIf { repo.state.value.circleBubbles==app.submarine.core.CircleBubbles.AUDIO }
                    val saved=recordVideoCircle(context,texture,rotation,file,cameras,controls,meter,mediaSettings.circleStabilization) {
                        waitUntilRelease(stop,VIDEO_CIRCLE_SECONDS)
                    }
                    if(saved) {
                        val recorded=controls.value
                        if(mediaSettings.rememberCircleCamera) {
                            val camera=when {
                                recorded.front -> "front"
                                recorded.telephoto -> "telephoto"
                                else -> "rear"
                            }
                            repo.lastCircleCamera(camera)
                        }
                        val confirm=if(holdVideo) true else {
                            val decision=CompletableDeferred<Boolean>()
                            reviewDecision=decision
                            reviewFile=file
                            started=0
                            controls.value=controls.value.copy(light=false)
                            decision.await()
                        }
                        flying=confirm
                        showCamera=false
                        val animationStart=SystemClock.elapsedRealtime()
                        if(confirm) {
                            val circle=repo.importVideoCircle(file)
                            deliverCircle?.invoke(circle) ?: latest(circle)
                        }
                        delay((240-(SystemClock.elapsedRealtime()-animationStart)).coerceAtLeast(0L))
                    } else { showCamera=false; delay(240) }
                } else {
                    val peaks=mutableListOf<Pair<Int,Int>>()
                    val recorder=if(android.os.Build.VERSION.SDK_INT>=31) MediaRecorder(context) else @Suppress("DEPRECATION") MediaRecorder()
                    try {
                        recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
                        recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                        recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                        recorder.setAudioEncodingBitRate(64000)
                        recorder.setAudioSamplingRate(44100)
                        recorder.setOutputFile(file.absolutePath)
                        recorder.prepare()
                        if(released.isCompleted) return@launch
                        recorder.start()
                        if(waitUntilRelease(released,60,recorder,peaks)) {
                            val elapsed=(SystemClock.elapsedRealtime()-started).toInt()
                            recorder.stop()
                            latest(repo.importVoice(file,VoiceWaveform.fromPeaks(elapsed,peaks)))
                        }
                    } finally { recorder.release() }
                }
            } catch(_:TimeoutCancellationException) {
                android.widget.Toast.makeText(context,"Камера не запустилась",android.widget.Toast.LENGTH_SHORT).show()
            } catch(e:CancellationException) { throw e }
            catch(e:Exception) {
                android.util.Log.w("SubmarineCapture","Recording failed",e)
                android.widget.Toast.makeText(context,"Не удалось сохранить запись",android.widget.Toast.LENGTH_SHORT).show()
            } finally {
                preview=null
                reviewFile=null
                reviewDecision=null
                showCamera=false
                videoStop=null
                started=0
                SharedAudio.recording(false)
                runCatching { audio?.abandonAudioFocusRequest(focus) }
                recordingChange(false)
                if(capturingVideo) {
                    videoRecordingChange(false)
                }
                file.delete()
            }
        }
    }
    val container by animateColorAsState(
        if(started>0) MaterialTheme.colorScheme.errorContainer else androidx.compose.ui.graphics.Color.Transparent,
        label="recordControlColor"
    )
    var actionPressed by remember { mutableStateOf(false) }
    val ink=if(!floating) MaterialTheme.colorScheme.primary
        else if(started>0L) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.onPrimary
    Surface(Modifier.padding(start=6.dp).width(ComposerActionTargetSize+extraWidth).height(maxOf(ComposerActionTargetSize,inputHeight)),
        shape=RoundedCornerShape(23.dp),color=container) {
        Box(Modifier.fillMaxSize()) {
            AnimatedVisibility(started>0,modifier=Modifier.align(Alignment.CenterStart).padding(end=48.dp),
                enter=fadeIn(),exit=fadeOut()) {
                val remaining=((if(video) VIDEO_CIRCLE_SECONDS else 60)-seconds).coerceAtLeast(0)
                Box(Modifier.width(60.dp),contentAlignment=Alignment.Center) {
                    Text("%d:%02d".format(remaining/60,remaining%60),softWrap=false,maxLines=1,style=MaterialTheme.typography.titleSmall)
                }
            }
            Box(contentAlignment=Alignment.Center,modifier=Modifier.align(Alignment.BottomEnd).offset(y=-ComposerActionBottomInset).size(ComposerActionTargetSize)
                .composerActionFlash(visualEnabled,ink)
                .onGloballyPositioned { recordControl=it.boundsInRoot().center }.semantics {
                role=Role.Button
                contentDescription=if(canSend) sendLabel else recordLabel
                if(!enabled) disabled()
                if(enabled && canSend) onClick(sendLabel) { tap(); true }
                else if(switchOnTap && canSwitch) onClick(switchLabel) { tap(); true }
                else if(radio && acceptsRecording) onClick("Ввести текст") { tap(); true }
                if(canSwitch) customActions=listOf(CustomAccessibilityAction(switchLabel) {
                    switchMode()
                    true
                })
            }.pointerInput(repo,lifecycle,modes,mode,holdVideo,enabled,canSend,canSwitch) {
                if(!enabled) return@pointerInput
                val swipeDistance=28.dp.toPx()
                val cancelDistance=100.dp.toPx()
                awaitEachGesture {
                    val down=awaitFirstDown()
                    down.consume()
                    actionPressed=true
                    try {
                        val first=withTimeoutOrNull(450L) {
                            var result:RecordGesture?=null
                            while(result==null) {
                                val change=awaitPointerEvent().changes.firstOrNull { it.id==down.id }
                                val delta=change?.position?.minus(down.position)
                                result=when {
                                    change==null || change.isConsumed -> RecordGesture.Cancel
                                    delta!=null && delta.y<=-swipeDistance && abs(delta.y)>abs(delta.x) ->
                                        if(!switchOnTap && canSwitch) RecordGesture.Switch else RecordGesture.Cancel
                                    delta!=null && abs(delta.x)>swipeDistance -> RecordGesture.Cancel
                                    change.changedToUpIgnoreConsumed() -> RecordGesture.Tap
                                    else -> null
                                }
                                if(result!=null) change?.consume()
                            }
                            result
                        }
                        when(first) {
                            RecordGesture.Tap -> tap()
                            RecordGesture.Switch -> {
                                switchMode()
                            }
                            RecordGesture.Cancel -> Unit
                            null -> {
                                if(!acceptsRecording) return@awaitEachGesture
                                if(radio) { if(!canSend) focusText(); return@awaitEachGesture }
                                val released=CompletableDeferred<Boolean>()
                                begin(released)
                                if(!video || holdVideo) try {
                                    while(true) {
                                        val change=awaitPointerEvent().changes.firstOrNull { it.id==down.id }
                                        if(change==null || change.isConsumed || change.position.x-down.position.x < -cancelDistance) break
                                        if(change.changedToUpIgnoreConsumed()) {
                                            change.consume(); released.complete(true); break
                                        }
                                        change.consume()
                                    }
                                } finally { released.complete(false) }
                            }
                        }
                    } finally { actionPressed=false }
                }
            }) {
                ComposerActionFace(when {
                    radio -> ComposerActionGlyph.RADIO
                    canSend && started==0L -> ComposerActionGlyph.SEND
                    video -> ComposerActionGlyph.VIDEO
                    else -> ComposerActionGlyph.VOICE
                },actionPressed,visualEnabled,recording=started>0L)
            }
            val camera=preview
            if(camera!=null) {
                VideoCircleRecording(porthole,selectedControls,cameras,holdVideo,(VIDEO_CIRCLE_SECONDS-seconds).coerceIn(0,VIDEO_CIRCLE_SECONDS),
                    recording=started>0,shown=showCamera,flying=flying,review=reviewFile,onTexture={ camera.complete(it) },
                    onTextureLost={ if(preview===camera && reviewFile==null && showCamera) capture?.cancel() },
                    toggleCamera={ controls.value=VideoCircleControls(front=!controls.value.front) },
                    toggleLight={ controls.value=controls.value.copy(light=!controls.value.light) },
                    cancel={
                        if(reviewFile!=null) reviewDecision?.complete(false)
                        else { showCamera=false; scope.launch { delay(240); capture?.cancel() } }
                    },finish={ if(reviewFile!=null) reviewDecision?.complete(true) else videoStop?.complete(true) },
                    holdControl=recordControl,bubbles=mediaSettings.circleBubbles,amplitude=videoAmplitude,
                    telephoto=mediaSettings.circleTelephoto,rimTint=mediaSettings.outgoingBubbleTint,onZoom={ factor ->
                        val current=controls.value
                        val max=cameras.firstOrNull { it.front==current.front }?.zoomLimit(current.telephoto) ?: 1f
                        controls.value=current.copy(zoom=(current.zoom*factor).coerceIn(1f,max))
                    },onTelephoto={ enabled -> controls.value=controls.value.copy(telephoto=enabled,zoom=1f,light=false) })
            }
        }
    }
}

internal enum class ComposerMode { VOICE, VIDEO, RADIO }

internal fun composerModes(voice:Boolean,video:Boolean,radio:Boolean)=buildList {
    if(voice) add(ComposerMode.VOICE)
    if(video) add(ComposerMode.VIDEO)
    if(radio) add(ComposerMode.RADIO)
}

internal fun nextComposerMode(modes:List<ComposerMode>,current:ComposerMode):ComposerMode =
    if(modes.isEmpty()) current else modes[(modes.indexOf(current)+1)%modes.size]

internal class RecordingModeChange(val mode:ComposerMode)

@Composable internal fun RecordingModeNotice(change:RecordingModeChange?,radioActive:Boolean,historyBackdrop:ScrolledBackdrop?,
    modifier:Modifier=Modifier,cancelRadio:()->Unit) {
    var recent by remember { mutableStateOf<ComposerMode?>(null) }
    LaunchedEffect(change) {
        recent=change?.mode
        if(change!=null) {
            delay(950)
            recent=null
        }
    }
    val current=if(radioActive) ComposerMode.RADIO else recent
    var displayed by remember { mutableStateOf(current ?: ComposerMode.VOICE) }
    SideEffect { if(current!=null) displayed=current }
    val reserved by animateFloatAsState(if(radioActive) 1f else 0f,tween(180),label="Recording mode notice space")
    AnimatedVisibility(current!=null,modifier=modifier.layout { measurable,constraints ->
        val child=measurable.measure(constraints.copy(minHeight=0))
        val gap=10.dp.roundToPx()
        val occupied=child.height+gap
        val height=(occupied*reserved).roundToInt()
        layout(child.width,height) { child.placeRelative(0,height-occupied) }
    },enter=fadeIn()+scaleIn(initialScale=.9f),exit=fadeOut()+scaleOut(targetScale=.9f)) {
        val shape=CircleShape
        Surface(modifier=Modifier.conversationControlBackdrop(shape,historyBackdrop)
            .then(if(radioActive) Modifier.clickable(role=Role.Button,onClick=cancelRadio) else Modifier),shape=shape,
            color=frostedTint(MaterialTheme.colorScheme.floatingSurface),
            contentColor=MaterialTheme.colorScheme.onSurface) {
            AnimatedContent(current ?: displayed,
                transitionSpec={ (fadeIn(tween(160))+slideInVertically(tween(190)) { it/4 })
                    .togetherWith(fadeOut(tween(130))+slideOutVertically(tween(170)) { -it/4 })
                    .using(SizeTransform { _,_ -> tween(190) }) },
                contentAlignment=Alignment.CenterEnd,label="Recording mode") { mode ->
                val icon=when(mode) {
                    ComposerMode.VIDEO -> Icons.Outlined.Videocam
                    ComposerMode.VOICE -> Icons.Outlined.Mic
                    ComposerMode.RADIO -> Icons.Outlined.Sensors
                }
                val label=when(mode) {
                    ComposerMode.VIDEO -> stringResource(LocalizedStrings.ui_video_message)
                    ComposerMode.VOICE -> stringResource(LocalizedStrings.ui_voice_message)
                    ComposerMode.RADIO -> "Передача азбукой Морзе"
                }
                Row(Modifier.heightIn(min=40.dp).padding(horizontal=16.dp,vertical=8.dp),verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    Icon(icon,null,Modifier.size(18.dp))
                    Text(label,style=MaterialTheme.typography.labelLarge,softWrap=false,maxLines=1)
                }
            }
        }
    }
}

private fun touchVibrationEnabled(context:android.content.Context):Boolean {
    val settings=context.contentResolver
    return android.provider.Settings.System.getInt(settings,android.provider.Settings.System.HAPTIC_FEEDBACK_ENABLED,1)!=0 &&
        android.provider.Settings.System.getInt(settings,"haptic_feedback_intensity",1)!=0
}

@Composable internal fun VoiceHapticSettings() {
    val context=LocalContext.current
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    var enabled by remember {mutableStateOf(touchVibrationEnabled(context))}
    DisposableEffect(lifecycle) {
        val observer=LifecycleEventObserver {_,event -> if(event==Lifecycle.Event.ON_RESUME) enabled=touchVibrationEnabled(context)}
        lifecycle.addObserver(observer)
        onDispose {lifecycle.removeObserver(observer)}
    }
    if(!enabled) {
        SettingsHint(stringResource(LocalizedStrings.ui_in_android_the_vibration_response_to_the))
        TextButton(onClick={context.startActivity(android.content.Intent(android.provider.Settings.ACTION_SOUND_SETTINGS))}) {Text(stringResource(LocalizedStrings.ui_android_sound_and_vibration))}
    }
}
