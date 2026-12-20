package app.submarine.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import app.submarine.net.CallController
import app.submarine.net.CallPhase
import app.submarine.net.CallState

internal enum class WaitingEffect { STILL, RING, SCAN, CONNECT }
private const val SONAR_PING_START_MS=90

internal fun waitingEffect(phase: CallPhase): WaitingEffect = when (phase) {
    CallPhase.INCOMING -> WaitingEffect.RING
    CallPhase.CONNECTING -> WaitingEffect.CONNECT
    CallPhase.OUTGOING -> WaitingEffect.SCAN
    CallPhase.PERMISSION, CallPhase.ACTIVE, CallPhase.ENDED -> WaitingEffect.STILL
}

@Composable
internal fun CallSonar(call: CallState, controller: CallController, diameter:Dp=140.dp) {
    val effect = waitingEffect(call.phase)
    val ink = if (MaterialTheme.colorScheme.surface.luminance() > .5f) Color(0xff207750) else Color(0xff82eaa4)
    Crossfade(effect, modifier = Modifier.requiredSize(diameter), animationSpec = tween(240), label = "callEffect") { mode ->
        if (mode == WaitingEffect.STILL) return@Crossfade
        val playback = if(mode==WaitingEffect.SCAN) controller.sonarLoop.collectAsState() else null
        key(call.id) {
            val period = if (mode == WaitingEffect.RING) 2000 else 2200
            val progress = rememberInfiniteTransition(label = "callWaiting").animateFloat(
                0f, 1f, infiniteRepeatable(tween(period,easing=LinearEasing)),label="sonarPhase"
            )
            val beam = remember(ink) { Brush.sweepGradient(0f to Color.Transparent, .78f to Color.Transparent,
                .995f to ink.copy(alpha = .55f), 1f to Color.Transparent) }
            Canvas(Modifier.requiredSize(diameter)) {
                val frame = progress.value
                val loop=playback?.value
                val audioMs=loop?.positionMs(System.nanoTime())
                val scale=diameter.value/140f
                val radius = 68.dp.toPx()*scale
                when (mode) {
                    WaitingEffect.RING -> {
                        repeat(3) { ring ->
                            val wave = (frame + ring / 3f) % 1f
                            val opacity = .72f * (wave * 8).coerceAtMost(1f) * (1f - wave)
                            drawCircle(ink.copy(alpha = opacity), (50f + 18f * wave).dp.toPx()*scale,
                                style = Stroke(2.dp.toPx()))
                        }
                    }
                    WaitingEffect.SCAN -> {
                        drawCircle(ink.copy(alpha = .16f), radius, style = Stroke(1.dp.toPx()))
                        drawCircle(ink.copy(alpha = .10f), 59.dp.toPx()*scale, style = Stroke(1.dp.toPx()))
                        // Keep the sweep continuous when the audio clock samples or loops.
                        rotate(frame * 360f) { drawCircle(beam, radius) }
                        if(loop!=null && audioMs!=null) {
                            // The first audible attack in sonar_waiting.mp3 begins at 90 ms.
                            val elapsed=audioMs-SONAR_PING_START_MS
                            if(elapsed>=0 && loop.durationMs>SONAR_PING_START_MS) {
                                val pulse=(elapsed/(loop.durationMs-SONAR_PING_START_MS)).coerceIn(0f,1f)
                                drawCircle(ink.copy(alpha=.75f*(1-pulse)),(50+18*pulse).dp.toPx()*scale,style=Stroke(1.5.dp.toPx()))
                            }
                        }
                    }
                    WaitingEffect.CONNECT -> {
                        val r = 58.dp.toPx()*scale
                        repeat(2) { arc ->
                            drawArc(ink, frame * 360 + arc * 180, 78f, false, center - Offset(r,r), Size(2*r,2*r),
                                style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
                        }
                    }
                    WaitingEffect.STILL -> Unit
                }
            }
        }
    }
}
