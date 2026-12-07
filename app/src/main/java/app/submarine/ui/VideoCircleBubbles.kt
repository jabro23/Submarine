package app.submarine.ui

import android.animation.ValueAnimator
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

private val expandedBubbleLanes = floatArrayOf(-.54f,0f,.53f,-.27f,.26f,-.76f,.72f,-.12f,.12f)
private val bubbleSizeVariation=floatArrayOf(.46f,1f,.65f,.82f,.54f)
private const val audibleBubbleStrength=.065f
private data class AudioBubble(
    val started:Long,val lane:Float,val variant:Int,val life:Long,val scale:Float,val alpha:Float,val sway:Float
)

private data class TimedBubble(val lane:Float,val start:Float,val duration:Float,val scale:Float,val sway:Float)

private val subtleBubbles=listOf(
    TimedBubble(-.67f,.02f,.62f,.60f,-.57f),
    TimedBubble(-.59f,.094f,.49f,.85f,.63f),
    TimedBubble(.61f,.23f,.69f,.70f,-.38f),
    TimedBubble(.69f,.274f,.44f,.56f,.71f),
    TimedBubble(-.24f,.46f,.49f,.66f,-.65f)
)
private val thumbnailBubbles=listOf(
    TimedBubble(-.81f,.035f,.67f,.92f,-.58f),
    TimedBubble(-.75f,.15f,.46f,.60f,.76f),
    TimedBubble(.84f,.275f,.61f,.76f,.48f)
)

internal fun circleBubbleStrength(rms: Float): Float =
    ((rms-.010f)/.075f).coerceIn(0f,1f).pow(.78f)

private fun bubbleFade(age:Float,fadeIn:Float,fadeOut:Float):Float {
    val edge=minOf(age/fadeIn,(1f-age)/fadeOut,1f).coerceAtLeast(0f)
    return edge*edge*(3f-2f*edge)
}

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
    var thumbnailWave by remember(id) { mutableIntStateOf(0) }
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
            val random=Random(29)
            val pending=mutableListOf<AudioBubble>()
            var lastSpawn=0L
            var nextBurst=0L
            var previousStrength=0f
            var wave=0
            while(ValueAnimator.areAnimatorsEnabled()) {
                if(audioBubbles.isEmpty() && currentIntensity()<=audibleBubbleStrength) {
                    pending.clear()
                    nextBurst=0L
                    previousStrength=0f
                    snapshotFlow { currentIntensity()>audibleBubbleStrength }.first { it }
                }
                val now=withFrameNanos { it }
                val strength=currentIntensity().coerceIn(0f,1f)
                audioBubbles.removeAll {now-it.started>=it.life}
                if(strength<=audibleBubbleStrength) {
                    pending.clear()
                    nextBurst=0L
                } else {
                    val hit=strength-previousStrength>.22f && now-lastSpawn>55_000_000L
                    if(now>=nextBurst || hit) {
                        val lane=expandedBubbleLanes[wave%expandedBubbleLanes.size]
                        val count=1+(strength*(2.2f+1.6f*random.nextFloat())).toInt()
                        var startsAt=now
                        repeat(count) { member ->
                            val variant=(wave+member)%bubbleSizeVariation.size
                            val offset=(random.nextFloat()-.5f)*.13f
                            val scale=(.65f+strength*.94f)*bubbleSizeVariation[variant]
                            val pace=.78f+random.nextFloat()*.74f
                            val life=(2_050_000_000L*pace/(.75f+strength*1.48f)).toLong()
                            val sway=(random.nextFloat()-.5f)*2f
                            pending.add(AudioBubble(startsAt,lane+offset,variant,life,scale,.48f+strength*.44f,sway))
                            startsAt+=random.nextLong(18_000_000L,96_000_000L)
                        }
                        lastSpawn=now
                        val gap=(395f-250f*strength)*(.72f+random.nextFloat()*.59f)
                        nextBurst=now+(gap*1_000_000).toLong()
                        wave++
                    }
                    for(particle in pending) {
                        if(particle.started<=now) audioBubbles.add(particle.copy(started=now))
                    }
                    pending.removeAll { it.started<=now }
                }
                previousStrength=strength
                if(audioBubbles.isNotEmpty()) audioFrame=now
            }
            return@LaunchedEffect
        }
        if(!continuous && (id==null || visits?.add(id)!=true)) {
            phase.snapTo(1f)
            return@LaunchedEffect
        }
        suspend fun rise() {
            phase.snapTo(0f)
            phase.animateTo(1f,tween(if(continuous) 3100 else 2100,easing=LinearEasing))
        }
        if(continuous) {
            while(ValueAnimator.areAnimatorsEnabled()) {
                rise()
                delay(260)
            }
        } else repeat(3) {
            thumbnailWave=it
            rise()
        }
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
        fun bubble(lane:Float,index:Int,travel:Float,bubbleScale:Float,alpha:Float,sway:Float) {
            if(alpha<=.001f) return
            val desiredRadius=(3.6f+index%4*.66f).dp.toPx()*bubbleScale
            val maxX=(minOf(bubbleCenter.x,size.width-bubbleCenter.x)-desiredRadius-3.dp.toPx()*bubbleScale).coerceAtLeast(0f)
            val initialX=(radius*lane).coerceIn(-maxX,maxX)
            val drift=sin(travel*4.8f)*sway*minOf(travel*2f,1f)*5.dp.toPx()
            val dx=(initialX+drift).coerceIn(-maxX,maxX)
            val innerX=(abs(initialX)-desiredRadius-2.dp.toPx()).coerceIn(0f,radius)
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
                val travel=age*(.74f+.26f*age)
                val fade=bubbleFade(age,.21f,if(toTop) .16f else .26f)
                bubble(item.lane,item.variant,travel,item.scale,fade*item.alpha,item.sway)
            }
        } else {
            val progress=phase.value
            val strength=intensity().coerceIn(0f,1f)
            if(progress>=1f || strength<=0f) return@drawWithContent
            val scale=if(continuous) .78f+strength*.22f else (radius/88.dp.toPx()).coerceAtMost(1f)
            val particles=if(continuous) subtleBubbles else thumbnailBubbles
            val direction=if(!continuous && thumbnailWave%2!=0) -1f else 1f
            for((index,item) in particles.withIndex()) {
                val age=((progress-item.start)/item.duration).coerceIn(0f,1f)
                val fade=bubbleFade(age,.24f,if(toTop) .18f else .32f)
                bubble(item.lane*direction,index,age,scale*item.scale,fade*strength*.65f,item.sway*direction)
            }
        }
    }
}
