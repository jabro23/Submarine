package app.submarine.ui

import android.animation.ValueAnimator
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt

private val expandedBubbleLanes = floatArrayOf(-.54f,0f,.53f,-.27f,.26f,-.76f,.72f,-.12f,.12f)
private val subtleBubbleLanes = floatArrayOf(-.62f,-.30f,.30f,.62f)
private val thumbnailBubbleLanes = floatArrayOf(-.71f,.785f,-.86f)
private val bubbleSizeVariation=floatArrayOf(.43f,1f,.63f,.83f,.51f)
private val bubbleSpeedVariation=floatArrayOf(1.16f,.74f,1.31f,.90f,1.05f)
private data class AudioBubble(val started:Long,val index:Int,val life:Long,val scale:Float,val alpha:Float)

internal fun circleBubbleStrength(rms: Float): Float =
    ((rms-.010f)/.075f).coerceIn(0f,1f).pow(.78f)

/** Paint above the upper shoulders of the porthole within the existing item bounds. */
@Composable internal fun Modifier.videoCircleBubbles(
    enabled:Boolean,
    circleFraction:Float=1f,
    continuous:Boolean=false,
    id:String?=null,
    visits:MutableSet<String>?=null,
    audioReactive:Boolean=false,
    toTop:Boolean=false,
    circleBounds:(()->Rect?)?=null,
    intensity: () -> Float = { 1f }
):Modifier {
    val phase=remember(id) { Animatable(1f) }
    val audioBubbles=remember(id) { mutableStateListOf<AudioBubble>() }
    var audioFrame by remember(id) { mutableLongStateOf(0L) }
    val currentIntensity by rememberUpdatedState(intensity)
    val colors=MaterialTheme.colorScheme
    val outline=colors.onSurface
    val highlight=colors.primary
    val shadow=colors.surface
    var windowOrigin by remember { mutableStateOf(Offset.Unspecified) }
    LaunchedEffect(enabled,id,continuous,audioReactive) {
        audioBubbles.clear()
        if(!enabled || !ValueAnimator.areAnimatorsEnabled()) return@LaunchedEffect
        if(audioReactive) {
            var lastSpawn=0L
            var previousStrength=0f
            var index=0
            var wave=0
            while(ValueAnimator.areAnimatorsEnabled()) {
                if(audioBubbles.isEmpty() && currentIntensity()<=.065f) {
                    snapshotFlow { currentIntensity()>.065f }.first { it }
                }
                val now=withFrameNanos { it }
                val strength=currentIntensity().coerceIn(0f,1f)
                audioBubbles.removeAll {now-it.started>=it.life}
                val gap=((395f-260f*strength)*(.79f+(wave%4)*.12f)*1_000_000f).toLong()
                val hit=strength-previousStrength>.22f && now-lastSpawn>45_000_000L
                if(strength>.065f && (now-lastSpawn>=gap || hit)) {
                    val burst=1+(strength*3.99f).toInt()
                    for(member in 0 until burst) {
                        val variety=(wave+member)%bubbleSizeVariation.size
                        val lane=index%expandedBubbleLanes.size
                        val scale=(.68f+strength*.92f)*bubbleSizeVariation[variety]
                        val life=(2_050_000_000L*bubbleSpeedVariation[variety]/(.72f+strength*1.56f)).toLong()
                        audioBubbles.add(AudioBubble(now,lane,life,scale,.48f+strength*.44f))
                        index++
                    }
                    lastSpawn=now
                    wave++
                } else if(strength<=.065f) {
                    lastSpawn=0L
                }
                previousStrength=strength
                if(audioBubbles.isNotEmpty()) audioFrame=now
            }
            return@LaunchedEffect
        }
        if(!continuous && (id==null || visits?.add(id)!=true)) return@LaunchedEffect
        suspend fun rise() {
            phase.snapTo(0f)
            phase.animateTo(1f,tween(if(continuous) 3100 else 2100,easing=LinearEasing))
        }
        if(continuous) {
            while(ValueAnimator.areAnimatorsEnabled()) {
                rise()
                delay(260)
            }
        } else repeat(3) { rise() }
    }
    val placement=if(toTop || circleBounds!=null) Modifier.onGloballyPositioned {
        val origin=it.localToScreen(Offset.Zero)
        if(origin.isSpecified) windowOrigin=origin
    } else Modifier
    return then(placement).drawWithContent {
        drawContent()
        if(!enabled) return@drawWithContent

        val bounds=circleBounds?.invoke()
        if(circleBounds!=null && (bounds==null || !windowOrigin.isSpecified)) return@drawWithContent
        val radius=bounds?.width?.div(2f) ?: size.minDimension*circleFraction/2f
        val bubbleCenter=bounds?.center?.minus(windowOrigin) ?: center
        val windowOffsetY=if(windowOrigin.isSpecified) windowOrigin.y.coerceAtLeast(0f) else 0f
        fun bubble(lane:Float,index:Int,travel:Float,bubbleScale:Float,alpha:Float) {
            if(alpha<=.001f) return
            val desiredRadius=(3.6f+index%4*.66f).dp.toPx()*bubbleScale
            val maxX=(minOf(bubbleCenter.x,size.width-bubbleCenter.x)-desiredRadius-3.dp.toPx()*bubbleScale).coerceAtLeast(0f)
            val dx=(radius*lane+lane*travel*7.dp.toPx()*bubbleScale).coerceIn(-maxX,maxX)
            val innerX=(abs(dx)-desiredRadius-2.dp.toPx()).coerceIn(0f,radius)
            val rimY=sqrt(radius*radius-innerX*innerX)
            val headroom=bubbleCenter.y-rimY
            val bubbleRadius=desiredRadius.coerceAtMost(((headroom-6.dp.toPx())/2.5f).coerceAtLeast(0f))
            if(bubbleRadius<.75.dp.toPx()) return
            val startY=-rimY-bubbleRadius-1.dp.toPx()
            val availableRise=(bubbleCenter.y+startY-bubbleRadius-2.dp.toPx()).coerceAtLeast(0f)
            val rise=if(toTop) bubbleCenter.y+startY+windowOffsetY+bubbleRadius else minOf(availableRise,radius*(if(audioReactive) .52f else .32f))
            val y=startY-travel*rise
            val position=bubbleCenter+Offset(dx,y)
            if((!toTop && position.y<bubbleRadius) || availableRise<1.dp.toPx()) return
            drawCircle(highlight,bubbleRadius,position,alpha=alpha*.28f)
            drawCircle(shadow,bubbleRadius,position,alpha=alpha,style=Stroke(2.4.dp.toPx()*bubbleScale))
            drawCircle(outline,bubbleRadius,position,alpha=alpha,style=Stroke(1.15.dp.toPx()*bubbleScale))
            drawCircle(outline,bubbleRadius*.22f,position+Offset(-bubbleRadius*.31f,-bubbleRadius*.38f),alpha=alpha)
        }
        if(audioReactive) {
            for(item in audioBubbles) {
                val age=((audioFrame-item.started).toFloat()/item.life).coerceIn(0f,1f)
                val travel=age*(.78f+.22f*age)
                val fade=minOf(age/.075f,(1f-age)/(if(toTop) .065f else .24f),1f)
                bubble(expandedBubbleLanes[item.index],item.index,travel,item.scale,fade*item.alpha)
            }
        } else {
            val progress=phase.value
            val strength=intensity().coerceIn(0f,1f)
            if(progress>=1f || strength<=0f) return@drawWithContent
            val scale=if(continuous) .78f+strength*.22f else (radius/88.dp.toPx()).coerceAtMost(1f)
            val lanes=if(continuous) subtleBubbleLanes else thumbnailBubbleLanes
            for(index in lanes.indices) {
                val travel=((progress-index*.102f)/.69f).coerceIn(0f,1f)
                val fade=minOf(travel/.22f,(1f-travel)/(if(toTop) .055f else .37f),1f)
                val threshold=index*.12f
                val appear=((strength-threshold)/(1f-threshold)).coerceIn(0f,1f)
                bubble(lanes[index],index,travel,scale,fade*appear*.65f)
            }
        }
    }
}
