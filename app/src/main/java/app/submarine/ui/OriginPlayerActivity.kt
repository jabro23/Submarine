package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import android.os.Bundle
import android.view.Gravity
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.animation.core.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.res.painterResource
import app.submarine.R
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.submarine.SubmarineApp

class OriginPlayerActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawableResource(android.R.color.transparent)
        window.setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        setFinishOnTouchOutside(true)
        val repo = (application as SubmarineApp).repository
        setContent {
            val settings=repo.state.collectAsState()
            val showPlayhead by remember(settings) { derivedStateOf { settings.value.showAudioPlayhead } }
            LaunchedEffect(SharedAudio.fileId){ if(SharedAudio.fileId==null) finish() }
            MaterialTheme(colorScheme=darkColorScheme()) {
                Surface(shape=RoundedCornerShape(28.dp)) {
                    Column(Modifier.widthIn(max=320.dp).padding(12.dp)) {
                        Row(verticalAlignment=Alignment.CenterVertically) {
                            Image(painterResource(R.drawable.ic_launcher_foreground),null,Modifier.size(38.dp))
                            Text(SharedAudio.trackTitle,Modifier.weight(1f).padding(start=8.dp),
                                maxLines=1,overflow=TextOverflow.Ellipsis)
                            PlaybackBars(SharedAudio.playing,
                                if(SharedAudio.duration>0) SharedAudio.position.toFloat()/SharedAudio.duration else null,
                                showPlayhead)
                            IconButton(onClick={SharedAudio.close();finish()},modifier=Modifier.offset(y=(-6).dp)) {
                                Icon(Icons.Default.Close,stringResource(LocalizedStrings.ui_close_the_player))
                            }
                        }
                        var dragging by remember(SharedAudio.fileId){ mutableStateOf<Float?>(null) }
                        val duration=SharedAudio.duration.coerceAtLeast(1)
                        val position=dragging ?: SharedAudio.position.toFloat()
                        Row(verticalAlignment=Alignment.CenterVertically) {
                            Text(playerTime(position.toInt()),style=MaterialTheme.typography.labelSmall)
                            Slider(value=position.coerceIn(0f,duration.toFloat()),onValueChange={dragging=it},
                                onValueChangeFinished={dragging?.let {SharedAudio.seek(it.toInt())};dragging=null},
                                colors=if(showPlayhead) SliderDefaults.colors() else SliderDefaults.colors(
                                    thumbColor=Color.Transparent,disabledThumbColor=Color.Transparent),
                                valueRange=0f..duration.toFloat(),enabled=SharedAudio.ready,modifier=Modifier.weight(1f))
                            Text(playerTime(duration),style=MaterialTheme.typography.labelSmall)
                        }
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceEvenly) {
                            IconButton(onClick={SharedAudio.skip(-1)},enabled=SharedAudio.hasPrevious) { Icon(Icons.Default.SkipPrevious,stringResource(LocalizedStrings.ui_previous_track)) }
                            IconButton(onClick=SharedAudio::toggle) {
                                Icon(if(SharedAudio.playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                                    if(SharedAudio.playing) stringResource(LocalizedStrings.ui_pause) else stringResource(LocalizedStrings.ui_reproduce))
                            }
                            IconButton(onClick={SharedAudio.skip(1)},enabled=SharedAudio.hasNext) { Icon(Icons.Default.SkipNext,stringResource(LocalizedStrings.ui_next_track)) }
                        }
                    }
                }
            }
        }
    }
}

internal fun playerTime(ms:Int):String {
    val seconds=ms.coerceAtLeast(0)/1000
    return "${seconds/60}:${(seconds%60).toString().padStart(2,'0')}"
}

@Composable private fun PlaybackBars(playing:Boolean,progress:Float?,showPlayhead:Boolean) {
    val amplitude by animateFloatAsState(if(playing) 1f else 0f,tween(240),label="Высота полосок")
    val phase=if(playing || amplitude>0f) {
        rememberInfiniteTransition(label="Воспроизведение").animateFloat(
            0f,6.283185f,infiniteRepeatable(tween(1080,easing=LinearEasing)),label="Движение").value
    } else 0f
    Canvas(Modifier.size(24.dp,24.dp)) {
        val colors=listOf(Color(0xffffc161),Color(0xffffad45),Color(0xffff993c),Color(0xffff8536),Color(0xfff57744))
        val width=3.dp.toPx()
        val inset=3.dp.toPx()
        val barHeight=(size.height-2*inset-width).coerceAtLeast(0f)
        colors.forEachIndexed { i,color ->
            val x=size.width*(i+0.5f)/colors.size
            val base=size.height-inset-width/2
            val height=width*0.12f+amplitude*barHeight*(.55f+.42f*kotlin.math.sin(phase+i*1.9f))
            drawLine(color,Offset(x,base),Offset(x,base-height),width,StrokeCap.Round)
        }
        if(showPlayhead && progress!=null) drawAudioPlayhead(progress,Color.White.copy(alpha=.92f))
    }
}

internal fun DrawScope.drawAudioPlayhead(progress:Float, color:Color) {
    val stroke = minOf(2.dp.toPx(), size.width, size.height)
    if(stroke<=0f) return
    val inset = stroke/2
    val x = inset+(size.width-stroke)*progress.coerceIn(0f,1f)
    drawLine(color,Offset(x,inset),Offset(x,size.height-inset),stroke,StrokeCap.Round)
}
