package app.submarine.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.submarine.data.AudioSpectrumWindow
import app.submarine.core.MAX_HEADER_EQUALIZER_BLUR_DP
import app.submarine.core.HeaderEqualizerEffect
import app.submarine.R.string as LocalizedStrings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.sin

@Composable internal fun HeaderAudioSpectrum(enabled:Boolean,color:Int,intensity:Float,blurDp:Float,
    effect:HeaderEqualizerEffect,modifier:Modifier=Modifier) {
    val track=SharedAudio.spectrumTrack
    val visible=enabled && SharedAudio.playing && track!=null
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    var levels by remember(track) { mutableStateOf(FloatArray(AudioSpectrumWindow.BAND_COUNT)) }
    LaunchedEffect(visible,track,lifecycle) {
        if(!visible || track==null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val windowSize=AudioSpectrumWindow.WINDOW_MS
            var preparedStart=-1
            var prefetch:Job?=null
            try {
                while(true) {
                    val position=SharedAudio.spectrumPositionMs()
                    val start=position/windowSize*windowSize
                    if(preparedStart==start) prefetch?.join()
                    val next=start+windowSize
                    if(position>=next-900 && next<SharedAudio.duration && preparedStart!=next) {
                        prefetch?.cancel()
                        preparedStart=next
                        prefetch=launch {
                            try { track.prepareWindowAt(next) }
                            catch(e:CancellationException) { throw e }
                            catch(_:Exception) { /* Playback can retry the window when it reaches it. */ }
                        }
                    }
                    levels=track.bandsAt(position)
                    delay(32)
                }
            } catch(e:CancellationException) { throw e }
            catch(_:Exception) { levels=FloatArray(AudioSpectrumWindow.BAND_COUNT) }
            finally { prefetch?.cancel() }
        }
    }
    AnimatedVisibility(visible,modifier,enter=fadeIn(tween(240)),exit=fadeOut(tween(260))) {
        AudioSpectrumBars(color,intensity,blurDp,effect,Modifier.fillMaxSize()) { levels }
    }
}

@Composable internal fun AudioSpectrumBars(rgb:Int,intensity:Float,blurDp:Float,
    effect:HeaderEqualizerEffect,modifier:Modifier=Modifier,levels:()->FloatArray) {
    val tint=if(rgb<0) MaterialTheme.colorScheme.primary else Color(rgb or 0xff000000.toInt())
    val phase=if(effect==HeaderEqualizerEffect.NONE) null else {
        rememberInfiniteTransition(label="Equalizer effect").animateFloat(0f,1f,
            infiniteRepeatable(tween(if(effect==HeaderEqualizerEffect.SHIMMER) 4600 else 2400,easing=LinearEasing)),
            label="Equalizer phase")
    }
    Box(modifier.blur(blurDp.coerceIn(0f,MAX_HEADER_EQUALIZER_BLUR_DP).dp).drawWithCache {
        val span=size.width/AudioSpectrumWindow.BAND_COUNT
        val width=span*.86f
        val floor=size.height*.93f
        fun gradient(color:Color)=Brush.verticalGradient(listOf(color,color.copy(alpha=.65f)),0f,floor)
        val base=gradient(tint)
        val colors=if(effect==HeaderEqualizerEffect.SHIMMER) {
            val hsv=FloatArray(3)
            android.graphics.Color.colorToHSV(tint.toArgb(),hsv)
            List(48) { index ->
                val hue=(hsv[0]+360f+72f*sin(2*PI*index/48).toFloat())%360f
                gradient(Color.hsv(hue,hsv[1].coerceAtLeast(.38f),hsv[2]))
            }
        } else emptyList()
        onDrawBehind {
            val bands=levels()
            val time=phase?.value ?: 0f
            for(i in bands.indices) {
                val level=bands[i].coerceIn(0f,1f)
                if(level<.02f || intensity<=0f) continue
                val height=size.height*.85f*level
                val motion=1f+i.toFloat()/bands.size-time
                val wave=if(effect==HeaderEqualizerEffect.WAVE) .72f+.28f*sin(motion*2*PI).toFloat() else 1f
                val brush=if(colors.isEmpty()) base else colors[(motion*colors.size).toInt()%colors.size]
                drawRoundRect(brush,
                    topLeft=Offset(span*i+(span-width)/2,floor-height),size=Size(width,height),
                    cornerRadius=CornerRadius(minOf(width,height)*.5f),alpha=(.38f+.40f*level)*intensity*wave)
            }
        }
    })
}

@Composable internal fun HeaderTrackDetails(enabled:Boolean,showBitrate:Boolean) {
    AnimatedVisibility(enabled && SharedAudio.playing,enter=fadeIn(tween(190))+expandVertically(tween(220),expandFrom=Alignment.Top),
        exit=fadeOut(tween(160))+shrinkVertically(tween(200),shrinkTowards=Alignment.Top)) {
        val remainingSeconds by remember { derivedStateOf {
            ((SharedAudio.duration-SharedAudio.position).coerceAtLeast(0)+999)/1000
        } }
        val title=if(SharedAudio.isVoiceTrack) stringResource(LocalizedStrings.ui_voice_message) else SharedAudio.headerTrackTitle
        val bitrate=SharedAudio.trackBitrate.takeIf { showBitrate }
        val typography=MaterialTheme.typography
        Surface(Modifier.padding(top=6.dp),shape=RoundedCornerShape(14.dp),
            color=MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha=.82f),
            contentColor=MaterialTheme.colorScheme.onSurface) {
            Row(Modifier.padding(horizontal=9.dp,vertical=5.dp),verticalAlignment=Alignment.CenterVertically,
                horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                Text(title,Modifier.weight(1f,fill=false),maxLines=1,overflow=TextOverflow.Ellipsis,style=typography.labelMedium)
                Text("−"+playerTime(remainingSeconds*1000)+" / "+playerTime(SharedAudio.duration),maxLines=1,softWrap=false,
                    color=MaterialTheme.colorScheme.primary,style=typography.labelSmall.copy(fontFeatureSettings="tnum"))
                if(bitrate!=null) {
                    Text(stringResource(LocalizedStrings.audio_header_bitrate_value,(bitrate+500L)/1000),maxLines=1,softWrap=false,
                        style=typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
