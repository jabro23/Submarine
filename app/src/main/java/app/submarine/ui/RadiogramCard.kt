package app.submarine.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.expandVertically
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Sensors
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.VolumeOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.submarine.core.MorseTimeline
import app.submarine.net.digest
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

internal const val RADIOGRAM_TITLE="Радиограмма"
internal fun radioKey(profile:String,message:String,text:String)=digest("$profile/$message/$text".encodeToByteArray())

@Composable internal fun RadiogramCard(profile:String,id:String,text:String,preview:RadioOptions?=null,modifier:Modifier=Modifier,
    backdrop:ScrolledBackdrop?=LocalScrolledBackdrop.current,onFirstPlayback:()->Unit={},
    onTranscriptGrowth:(Int)->Unit={},onTranscriptSettled:()->Unit={}) {
    val context=LocalContext.current
    val key=remember(profile,id,text) { radioKey(profile,id,text) }
    val track=remember(text) { MorseTimeline.encode(text) }
    val transcript=remember(text) { AnnotatedString(text) }
    val owner=LocalLifecycleOwner.current
    val options=preview ?: updatedRadioOptions.value ?: remember(context) { radioOptions(context) }
    var historyReady by remember(key) { mutableStateOf(preview!=null || RadiogramPlayer.hasCachedProgress(key)) }
    LaunchedEffect(key) {
        if(preview==null) RadiogramPlayer.load(context,key)
        historyReady=true
    }
    DisposableEffect(key,owner) {
        val observer=LifecycleEventObserver { _,event -> if(event==Lifecycle.Event.ON_STOP) RadiogramPlayer.pause(key) }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            if(preview==null) RadiogramPlayer.pause(key) else RadiogramPlayer.disposePreview(key)
        }
    }
    // The first visible layout must use the restored transcript, not the unread layout.
    if(!historyReady) return
    val progress by remember(key) { derivedStateOf { RadiogramPlayer.state(key) } }
    val transcriptVisible=progress.loading || progress.playing || progress.complete || progress.position>0 || progress.revealed>0
    val latestTranscriptSettled by rememberUpdatedState(onTranscriptSettled)
    val latestTranscriptGrowth by rememberUpdatedState(onTranscriptGrowth)
    var transcriptHeight by remember(key) { mutableIntStateOf(0) }
    LaunchedEffect(key) {
        var previous=transcriptHeight
        snapshotFlow { transcriptHeight }.collect { height ->
            val growth=height-previous
            previous=height
            if(growth>0) latestTranscriptGrowth(growth)
        }
    }
    DisposableEffect(key) { onDispose { latestTranscriptSettled() } }
    val scope=rememberCoroutineScope()
    val speed=progress.playbackSpeed ?: progress.speed ?: options.speed
    var settings by remember(key) { mutableStateOf(false) }
    if(settings) RadiogramSettingsDialog(backdrop,close={settings=false})
    val pulse=progress.playing && track.pulseAt(progress.position)!=null
    val gain by animateFloatAsState(if(pulse) 1f else 0f,tween(if(pulse) 40 else 160),label="radio signal")
    val accent=if(options.style==RadioStyle.RECEIVER) Color(0xFFFFCE76) else Color(0xFFA3FAAA)
    val shape=RoundedCornerShape(19.dp)
    val display=RoundedCornerShape(11.dp)
    val metal=if(options.style==RadioStyle.RECEIVER) listOf(Color(0xFF34454A),Color(0xFF17272A),Color(0xFF0F1A1D))
        else listOf(Color(0xFF1E3930),Color(0xFF10241D),Color(0xFF081713))
    val ink=Color(0xFFDCECE4)
    Column(modifier.widthIn(min=200.dp,max=320.dp).clip(shape)
        .background(Brush.verticalGradient(metal)).border(1.dp,Brush.verticalGradient(listOf(Color(0xFF728982),Color(0xFF24332F))),shape)
        .padding(11.dp),verticalArrangement=Arrangement.spacedBy(7.dp)) {
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Outlined.Sensors,null,tint=ink)
            Column(Modifier.weight(1f)) {
                Text(RADIOGRAM_TITLE,color=ink,style=MaterialTheme.typography.titleSmall)
                Text("Азбука Морзе",color=ink.copy(alpha=.74f),style=MaterialTheme.typography.labelSmall)
            }
            val halo=if(options.glow) gain else 0f
            Box(Modifier.size(24.dp).background(Brush.radialGradient(listOf(accent.copy(alpha=.54f*halo),Color.Transparent)),CircleShape),
                contentAlignment=Alignment.Center) {
                Box(Modifier.size(11.dp).background(Brush.radialGradient(listOf(
                    Color(0xFF364831).let { androidx.compose.ui.graphics.lerp(it,accent,gain) },Color(0xFF27332C))),CircleShape)
                    .border(1.dp,Color(0xFF717D69),CircleShape))
            }
            if(preview==null) IconButton(onClick={settings=true},modifier=Modifier.size(36.dp)) {
                Icon(Icons.Outlined.Settings,"Настройки радиограмм",tint=ink,modifier=Modifier.size(18.dp))
            }
        }
        val letter=if(progress.complete && progress.playing) track.letterAt(progress.position) else
            track.lastLetterAt(progress.position).takeIf { progress.playing }
        val activeCode=track.letterAt(progress.position)?.code.orEmpty()
        Column {
            Box(Modifier.fillMaxWidth().clip(display).background(Color(0xFF061911))
                .border(1.dp,accent.copy(alpha=.22f),display)) {
                val animateTrace=progress.playing && android.animation.ValueAnimator.areAnimatorsEnabled()
                RadioScope(options.style,accent,gain,if(animateTrace) progress.position else 0,animateTrace,options.glow)
                if(activeCode.isNotEmpty() && progress.playing) Text(activeCode.replace('.','·').replace('-','−'),
                    Modifier.align(Alignment.BottomCenter).padding(bottom=3.dp),color=accent,fontFamily=FontFamily.Monospace,
                    style=MaterialTheme.typography.labelSmall)
            }
            val shownEnd=if(progress.complete) text.length else progress.revealed.coerceIn(0,text.length)
            RadioTranscriptReveal(transcriptVisible,Modifier.onSizeChanged { transcriptHeight=it.height },onSettled={
                scope.launch { withFrameNanos { }; latestTranscriptSettled() }
            }) {
                val highlight=letter?.takeIf { it.textEnd<=shownEnd }
                val shine=if(highlight==null) 0f else (1f-(progress.position-highlight.end).coerceAtLeast(0)/360f).coerceIn(0f,1f)
                RadiogramTranscript(transcript,showCursor=!progress.complete &&
                    (options.style!=RadioStyle.TERMINAL || progress.position/420%2==0),ink=ink,accent=accent,
                    monospace=options.style!=RadioStyle.RECEIVER,
                    modifier=Modifier.padding(top=7.dp).fillMaxWidth().clip(display)
                        .background(Color(0xFF0A1713)).padding(8.dp),revealedLength=shownEnd,
                    highlightStart=highlight?.textStart ?: 0,highlightEnd=highlight?.textEnd ?: 0,highlightStrength=shine)
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal=3.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)) {
            IconButton(onClick={
                RadiogramPlayer.toggle(context,key,track,options,preview==null)
                if(!transcriptVisible && RadiogramPlayer.state(key).loading) onFirstPlayback()
            },
                modifier=Modifier.size(48.dp)) {
                Box(Modifier.size(42.dp).background(Brush.verticalGradient(listOf(Color(0xFF33483F),Color(0xFF14251C))),CircleShape)
                    .border(1.dp,accent.copy(alpha=.56f),CircleShape),contentAlignment=Alignment.Center) {
                    Crossfade(progress.playing || progress.loading,animationSpec=tween(140),label="radio play") { playing ->
                        Icon(if(playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            if(playing) "Пауза" else if(progress.complete) "Воспроизвести снова" else "Воспроизвести",tint=accent)
                    }
                }
            }
            Column(Modifier.weight(1f).padding(start=6.dp),verticalArrangement=Arrangement.spacedBy(3.dp)) {
                Text(if(progress.failed) "Звук недоступен" else
                    "${radioTime(speed.elapsed(progress.position))} / ${radioTime(speed.elapsed(track.duration))}",
                    color=ink,style=MaterialTheme.typography.labelSmall,maxLines=2)
                LinearProgressIndicator(progress={ (progress.position.toFloat()/track.duration.coerceAtLeast(1)).coerceIn(0f,1f) },
                    modifier=Modifier.fillMaxWidth().height(4.dp),color=accent,trackColor=accent.copy(alpha=.16f),
                    drawStopIndicator={})
            }
            TextButton(onClick={RadiogramPlayer.speed(key,speed.next())},contentPadding=PaddingValues(horizontal=6.dp)) {
                AnimatedContent(speed,label="radio speed") { Text(it.label,color=accent,maxLines=1,softWrap=false) }
            }
        }
        AnimatedVisibility(progress.needsSound && options.requireSound,
            enter=expandVertically(expandFrom=Alignment.Top)+fadeIn(),exit=shrinkVertically(shrinkTowards=Alignment.Top)+fadeOut()) {
            Surface(shape=RoundedCornerShape(16.dp),color=Color(0xFF293C36),
                contentColor=ink,modifier=Modifier.fillMaxWidth().semantics { liveRegion=LiveRegionMode.Polite }) {
                Row(Modifier.padding(horizontal=11.dp,vertical=8.dp),
                    horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically) {
                    Icon(Icons.Outlined.VolumeOff,null,Modifier.size(18.dp),tint=accent)
                    Text("Включите звук, чтобы прослушать",style=MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

@Composable private fun RadioTranscriptReveal(visible:Boolean,modifier:Modifier,onSettled:()->Unit,content:@Composable ()->Unit) {
    val expansion=animateFloatAsState(if(visible) 1f else 0f,tween(if(visible) 260 else 160),
        label="radio transcript reveal",finishedListener={ onSettled() })
    // Measure the transcript while it is collapsed so playback only animates the visible height.
    Layout(content=content,modifier=modifier.clipToBounds().graphicsLayer { alpha=expansion.value }) { children,constraints ->
        val child=children.single().measure(constraints.copy(minHeight=0))
        val height=(child.height*expansion.value).roundToInt().coerceAtLeast(constraints.minHeight)
        layout(child.width,height) {
            if(height>0) child.placeRelative(0,0)
        }
    }
}

@Composable internal fun RadiogramTranscript(text:AnnotatedString,showCursor:Boolean,ink:Color,accent:Color,
    monospace:Boolean,modifier:Modifier=Modifier,revealedLength:Int=text.length,
    highlightStart:Int=0,highlightEnd:Int=0,highlightStrength:Float=0f) {
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val visibleText=if(revealedLength<text.length) Modifier.clearAndSetSemantics { this.text=text.subSequence(0,revealedLength) } else Modifier
    Text(text,modifier.then(visibleText).drawWithContent {
        val result=layout
        val revealed=revealedLength.coerceAtMost(result?.layoutInput?.text?.length ?: text.length)
        if(result!=null && highlightStrength>0f && highlightStart<highlightEnd && highlightEnd<=revealed) {
            drawPath(result.getPathForRange(highlightStart,highlightEnd),accent.copy(alpha=highlightStrength*.22f))
        }
        when {
            revealedLength>=text.length -> drawContent()
            result!=null && revealed>0 -> clipPath(result.getPathForRange(0,revealed)) { this@drawWithContent.drawContent() }
        }
        if(showCursor && result!=null) {
            val caret=result.getCursorRect(revealed)
            val width=minOf(3.dp.toPx(),size.width)
            val left=caret.left.coerceIn(0f,(size.width-width).coerceAtLeast(0f))
            drawRect(accent,Offset(left,caret.top+caret.height*.18f),Size(width,caret.height*.64f))
        }
    },color=ink,fontFamily=if(monospace) FontFamily.Monospace else FontFamily.Default,
        style=MaterialTheme.typography.bodyMedium,onTextLayout={layout=it})
}

private fun radioTime(ms:Int):String {
    val seconds=ms/1000
    return "${seconds/60}:${(seconds%60).toString().padStart(2,'0')}"
}

@Composable private fun RadioScope(style:RadioStyle,ink:Color,gain:Float,position:Int,playing:Boolean,glow:Boolean) {
    Canvas(Modifier.fillMaxWidth().height(55.dp)) {
        val center=Offset(size.width*.5f,size.height*.87f)
        val width=size.width
        val height=size.height
        if(style==RadioStyle.RECEIVER) {
            val radius=height*.70f
            for(tick in 0..10) {
                val angle=PI*(1.12+tick*.076)
                fun point(r:Float)=center+Offset(cos(angle).toFloat()*r,sin(angle).toFloat()*r)
                drawLine(ink.copy(alpha=.56f),point(radius-5.dp.toPx()),point(radius),strokeWidth=1.dp.toPx())
            }
            val angle=PI*(1.14+.68*gain)
            drawLine(ink,center,center+Offset(cos(angle).toFloat()*radius,sin(angle).toFloat()*radius),2.dp.toPx())
            drawCircle(ink.copy(alpha=.7f),2.dp.toPx(),center)
        } else {
            for(i in 1..8) drawLine(ink.copy(alpha=.09f),Offset(0f,height*i/9),Offset(width,height*i/9))
            val targetWidth=if(style==RadioStyle.SONAR) width*.72f else width
            if(style==RadioStyle.SONAR) {
                for(i in 1..10) drawLine(ink.copy(alpha=.10f),Offset(width*i/11,0f),Offset(width*i/11,height))
                val radar=Offset(width*.88f,height*.5f)
                val radius=height*.37f
                drawCircle(ink.copy(alpha=.20f),radius,radar,style=androidx.compose.ui.graphics.drawscope.Stroke(1.dp.toPx()))
                if(playing) for(tail in 18 downTo 0) {
                    val a=(position-tail*28)*2*PI/2600
                    val tip=radar+Offset(cos(a).toFloat(),sin(a).toFloat())*radius
                    drawLine(ink.copy(alpha=(19-tail)/32f),radar,tip,1.dp.toPx())
                }
            }
            val trace=Path()
            for(i in 0..90) {
                val x=targetWidth*i/90
                val wave=sin(i*.67+position*.024)*sin(i*.21)
                val y=height*.48f+(wave*(.025+gain*.35)*height).toFloat()
                if(i==0) trace.moveTo(x,y) else trace.lineTo(x,y)
            }
            if(glow && gain>0f) drawPath(trace,ink.copy(alpha=.16f*gain),style=androidx.compose.ui.graphics.drawscope.Stroke(6.dp.toPx()))
            drawPath(trace,ink.copy(alpha=.44f+.55f*gain),style=androidx.compose.ui.graphics.drawscope.Stroke(1.4.dp.toPx()))
        }
    }
}

@Composable private fun RadiogramSettingsDialog(backdrop:ScrolledBackdrop?,close:()->Unit) {
    val screen=backdrop.takeIf { LocalPopupGlassSource.current==app.submarine.core.PopupGlassSource.SCREEN }
    MediaDialogWithAction(close,blurBehind=screen==null) { interactive,dismiss ->
        val shape=RoundedCornerShape(28.dp)
        val colors=MaterialTheme.colorScheme
        val scroll=rememberScrollState()
        Surface(Modifier.padding(20.dp).widthIn(max=440.dp).fillMaxWidth()
            .popupBackdrop(shape,screen,minimumBlur=10.dp),shape=shape,
            color=frostedTint(colors.surfaceContainerHigh,.88f)) {
            Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                Text("Радиограммы",style=MaterialTheme.typography.titleLarge)
                Column(Modifier.weight(1f,fill=false).heightIn(max=530.dp).verticalEdgeFade(scroll).verticalScroll(scroll)) {
                    RadiogramSettings(showHeading=false)
                }
                Button(onClick={dismiss(null)},enabled=interactive,modifier=Modifier.align(Alignment.End)) {
                    Text("Готово")
                }
            }
        }
    }
}

@Composable internal fun RadiogramSettings(showHeading:Boolean=true) {
    val context=LocalContext.current
    var options by remember { mutableStateOf(radioOptions(context)) }
    fun update(value:RadioOptions,saveSpeed:Boolean=false,saveStyle:Boolean=false) {
        options=value
        saveRadioOptions(context,value,saveSpeed,saveStyle)
    }
    if(showHeading) SettingsHeading("Радиограммы")
    Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
        for(style in RadioStyle.entries) FilterChip(selected=options.style==style,
            onClick={update(options.copy(style=style),saveStyle=true)},label={Text(style.title)})
        RadiogramCard("preview","settings","Приём. Связь установлена",options)
        Text("Скорость по умолчанию")
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            for(speed in RadioSpeed.entries) FilterChip(selected=options.speed==speed,
                onClick={update(options.copy(speed=speed),saveSpeed=true)},label={Text(speed.label)})
        }
        Text("Частота сигнала · ${options.frequency} Гц")
        Slider(options.frequency.toFloat(),{update(options.copy(frequency=it.toInt()))},valueRange=450f..950f)
        Toggle("Шум радиоэфира",options.noise) { update(options.copy(noise=it)) }
        Text("Громкость шума · ${options.volume*100/30}%")
        Slider(options.volume.toFloat(),{update(options.copy(volume=it.toInt()))},enabled=options.noise,valueRange=0f..30f)
        Toggle("Свечение индикаторов",options.glow) { update(options.copy(glow=it)) }
        Toggle("Прослушивать только со звуком",options.requireSound) { update(options.copy(requireSound=it)) }
    }
}
