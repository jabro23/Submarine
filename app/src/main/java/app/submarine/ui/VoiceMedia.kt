package app.submarine.ui

import android.Manifest
import android.content.pm.PackageManager
import app.submarine.data.AudioBytes
import app.submarine.data.VoiceWaveform
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.ui.semantics.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.submarine.core.Attachment
import app.submarine.data.Repository
import kotlinx.coroutines.*
import java.io.File

@Composable internal fun AudioAttachment(repo:Repository,author:String,file:Attachment,onDiscard:(()->Unit)?=null,modifier:Modifier=Modifier)=key(author,file.id) {
    val context=LocalContext.current.applicationContext
    val chat=LocalAudioChat.current
    val active=SharedAudio.author==author && SharedAudio.fileId==file.id
    val playing=active && SharedAudio.playing
    val ready=active && SharedAudio.ready
    val duration=if(ready) SharedAudio.duration else 0
    val position=if(active) SharedAudio.position else 0
    val error=active && SharedAudio.failed
    if(onDiscard!=null) DisposableEffect(author,file.id) { onDispose { if(SharedAudio.author==author && SharedAudio.fileId==file.id) SharedAudio.close() } }
    val initialWave=remember(repo,file.sha256) {repo.attachmentCache.peekWaveform(file.sha256)?.let(VoiceWaveform::unpack)}
    val waveform by produceState<VoiceWaveform?>(initialWave,repo,author,file.sha256) {
        try {
            value=VoiceWaveform.load(file.sha256,repo.attachmentCache) { repo.attachmentBytes(author,file) }
        } catch(e:CancellationException){throw e} catch(_:Exception){ /* Keep the ordinary audio slider. */ }
    }
    val total=if(duration>0) duration else waveform?.durationMs ?: 0
    val isDraft=onDiscard!=null
    val compactVoice = !isDraft && file.mime == "audio/x-submarine-voice"
    Surface(modifier=modifier,shape=RoundedCornerShape(if(isDraft) 28.dp else 20.dp),color=if(compactVoice) androidx.compose.ui.graphics.Color.Transparent else MaterialTheme.colorScheme.surfaceContainerHigh,
        shadowElevation=if(isDraft) 3.dp else 0.dp) {
        Row(Modifier.widthIn(max=if(isDraft) 420.dp else if(compactVoice) 240.dp else 270.dp).padding(if(compactVoice) 0.dp else 6.dp),verticalAlignment=Alignment.CenterVertically) {
            val playbackButton: @Composable () -> Unit = {
                FilledTonalIconButton(modifier=if(compactVoice) Modifier.size(36.dp) else Modifier, colors=if(compactVoice) IconButtonDefaults.filledTonalIconButtonColors(containerColor=MaterialTheme.colorScheme.primary,contentColor=MaterialTheme.colorScheme.onPrimary) else IconButtonDefaults.filledTonalIconButtonColors(),enabled=!active || ready || error,onClick={SharedAudio.play(context,repo,author,file,chat.takeIf { onDiscard==null })}) {if(active && !ready && !error) CircularProgressIndicator(Modifier.size(32.dp),strokeWidth=2.dp)
                    Icon(if(playing) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,if(playing) "Пауза" else if(file.mime=="audio/x-submarine-voice") "Прослушать голосовое" else "Воспроизвести")}
            }
            if (isDraft) playbackButton()
            Column(Modifier.weight(1f).padding(horizontal=6.dp)) {
                val playbackInfo: @Composable () -> Unit = {
                    if(error) Text("Не удалось открыть аудио",style=MaterialTheme.typography.labelSmall)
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
                val reveal=remember(file.id) {androidx.compose.animation.core.Animatable(0f)}
                LaunchedEffect(image) { if(image!=null) reveal.animateTo(1f,androidx.compose.animation.core.tween(230)) }
                Box(contentAlignment=Alignment.Center) {
                if(image!=null) {
                    val ink=MaterialTheme.colorScheme.primary
                    androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().height(28.dp).padding(horizontal=8.dp)) {
                        val step=size.width/VoiceWaveform.COLUMNS
                        val stroke=(step*.62f).coerceAtMost(4.dp.toPx())
                        val progress=if(total>0) position.toFloat()/total else 0f
                        for(i in image.levels.indices) {
                            val x=(i+.5f)*step
                            val half=(size.height-stroke).coerceAtLeast(0f)*image.levels[i]*0.5f*reveal.value
                            drawLine(ink.copy(alpha=reveal.value*(if((i+.5f)/VoiceWaveform.COLUMNS<=progress) 1f else .48f)),
                                androidx.compose.ui.geometry.Offset(x,size.height/2-half),
                                androidx.compose.ui.geometry.Offset(x,size.height/2+half+.01f),
                                strokeWidth=stroke,cap=androidx.compose.ui.graphics.StrokeCap.Round)
                        }
                    }
                }
                val clear=androidx.compose.ui.graphics.Color.Transparent
                Slider(modifier=if(compactVoice) Modifier.height(36.dp) else Modifier,colors=if(image==null) SliderDefaults.colors() else SliderDefaults.colors(activeTrackColor=clear,inactiveTrackColor=clear,disabledActiveTrackColor=clear,disabledInactiveTrackColor=clear,disabledThumbColor=clear),value=position.toFloat().coerceIn(0f,duration.coerceAtLeast(1).toFloat()),onValueChange={SharedAudio.seek(it.toInt())},valueRange=0f..duration.coerceAtLeast(1).toFloat(),enabled=ready)
                }
            }
            if (compactVoice) playbackButton()
            if(onDiscard!=null) IconButton(onClick=onDiscard) {
                Icon(Icons.Outlined.Close,"Убрать голосовое",Modifier.size(18.dp))
            }
        }
    }
}

@Composable internal fun VoiceRecordButton(repo:Repository,canSend:Boolean,send:()->Unit,attach:(Attachment)->Unit,extraWidth:Dp,inputHeight:Dp,onRecording:(Boolean)->Unit) {
    val context=LocalContext.current
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    val view=androidx.compose.ui.platform.LocalView.current
    val recordingChange by rememberUpdatedState(onRecording)
    val latest by rememberUpdatedState(attach)
    val tap by rememberUpdatedState { if(canSend) send() }
    var started by remember {mutableLongStateOf(0L)}
    var seconds by remember {mutableIntStateOf(0)}
    val peaks=remember { mutableListOf<Pair<Int,Int>>() }
    var recorder by remember {mutableStateOf<MediaRecorder?>(null)}
    val request=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        android.widget.Toast.makeText(context,if(it) "Удерживайте кнопку для записи" else "Для записи нужен микрофон",android.widget.Toast.LENGTH_SHORT).show()
    }
    fun release(){val old=recorder;recorder=null;runCatching {old?.release()};started=0;recordingChange(false)}
    DisposableEffect(lifecycle){
        val obs=LifecycleEventObserver {_,e->if(e==Lifecycle.Event.ON_STOP)release()}
        lifecycle.addObserver(obs);onDispose{lifecycle.removeObserver(obs);release()}
    }
    LaunchedEffect(started) {
        while(started>0) {
            val elapsed=(SystemClock.elapsedRealtime()-started).toInt()
            seconds=elapsed/1000
            recorder?.let { r -> runCatching { r.maxAmplitude }.getOrNull()?.let { peaks.add(elapsed to it) } }
            delay(80)
        }
    }
    val container by animateColorAsState(
        if(started>0) MaterialTheme.colorScheme.errorContainer else androidx.compose.ui.graphics.Color.Transparent,
        label="voiceControlColor"
    )
    Surface(
        modifier=Modifier.padding(start=6.dp).width(48.dp+extraWidth).height(inputHeight),
        shape=RoundedCornerShape(23.dp),color=container
    ) {
        Box(Modifier.fillMaxSize()) {
            AnimatedVisibility(started>0,modifier=Modifier.align(Alignment.CenterStart).padding(end=48.dp),
                enter=fadeIn(),exit=fadeOut()) {
                val remaining=(60-seconds).coerceIn(0,60)
                Box(Modifier.width(60.dp),contentAlignment=Alignment.Center) {
                    Text("%d:%02d".format(remaining/60,remaining%60),softWrap=false,maxLines=1,style=MaterialTheme.typography.titleSmall)
                }
            }
            Box(contentAlignment=Alignment.Center,modifier=Modifier.align(Alignment.CenterEnd).width(48.dp).fillMaxHeight().semantics {
                role=Role.Button
                contentDescription="Отправить. Удерживайте для записи голосового"
                if(canSend) onClick("Отправить") { tap(); true }
            }.pointerInput(repo,lifecycle) {
                detectTapGestures(onPress={
                    val short=withTimeoutOrNull(450L){tryAwaitRelease()}
                    if(short!=null) {
                        if(short) tap()
                    } else if(ContextCompat.checkSelfPermission(context,Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED) request.launch(Manifest.permission.RECORD_AUDIO)
                    else if(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                        val file=File.createTempFile("voice-",".m4a",context.cacheDir)
                        try {
                            val r=MediaRecorder(); recorder=r
                            r.setAudioSource(MediaRecorder.AudioSource.MIC);r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);r.setAudioEncodingBitRate(64000);r.setAudioSamplingRate(44100)
                            r.setOutputFile(file.absolutePath)
                            r.prepare()
                            if(repo.state.value.voiceStartVibration) view.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                            r.start()
                            peaks.clear()
                            seconds=0
                            started=SystemClock.elapsedRealtime()
                            recordingChange(true)
                            val keep=withTimeoutOrNull(60000L){tryAwaitRelease()} ?: true
                            if(recorder===r && keep){
                                val elapsed=(SystemClock.elapsedRealtime()-started).toInt()
                                val wave=VoiceWaveform.fromPeaks(elapsed,peaks)
                                r.stop(); release(); latest(repo.importVoice(file,wave))
                            }
                        } catch(e:CancellationException){throw e} catch(_:Exception){android.widget.Toast.makeText(context,"Не удалось сохранить запись",android.widget.Toast.LENGTH_SHORT).show()}
                        finally {release();file.delete()}
                    }
                })
            }) {
                Icon(if(started>0) Icons.Outlined.Mic else Icons.AutoMirrored.Outlined.Send,null,tint=MaterialTheme.colorScheme.primary)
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
        SettingsHint("В Android отключён виброотклик касаний. Чтобы почувствовать начало записи, включите его и выберите интенсивность выше нуля.")
        TextButton(onClick={context.startActivity(android.content.Intent(android.provider.Settings.ACTION_SOUND_SETTINGS))}) {Text("Звук и вибрация Android")}
    }
}
