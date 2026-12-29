package app.submarine.ui

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.Surface
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

internal class UnreadWaterMotion {
    data class Frame(val time:Float=0f,val tilt:Float=0f,val wave:Float=0f)
    var frame by mutableStateOf(Frame())
        private set
    private var velocity=0f
    private val recent=ArrayDeque<Frame>()

    fun delayedFrame(delaySeconds:Float):Frame {
        val current=frame
        val target=current.time-delaySeconds
        return recent.lastOrNull { it.time<=target } ?: recent.firstOrNull() ?: current
    }

    fun advance(seconds:Float,target:Float) {
        velocity=(velocity+(target-frame.tilt)*26f*seconds)*exp(-4.4f*seconds)
        recent.addLast(frame)
        while(recent.size>12) recent.removeFirst()
        frame=Frame(frame.time+seconds,(frame.tilt+velocity*seconds).coerceIn(-1f,1f),abs(velocity).coerceAtMost(2f))
    }
}

internal fun unreadWaterTilt(x:Float,y:Float,rotation:Int):Float {
    val screenX=when(rotation) {
        Surface.ROTATION_90 -> -y
        Surface.ROTATION_180 -> -x
        Surface.ROTATION_270 -> y
        else -> x
    }
    return (screenX/4.5f).coerceIn(-1f,1f)
}

@Composable internal fun rememberUnreadWaterMotion(active:Boolean):UnreadWaterMotion {
    val motion=remember { UnreadWaterMotion() }
    val context=LocalContext.current
    val view=LocalView.current
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(active,context,view,lifecycle) {
        if(!active) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val manager=context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            val sensor=manager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: manager?.getDefaultSensor(Sensor.TYPE_GRAVITY)
            var target=motion.frame.tilt
            val listener=object:SensorEventListener {
                override fun onAccuracyChanged(sensor:Sensor?,accuracy:Int) = Unit
                override fun onSensorChanged(event:SensorEvent) {
                    val next=unreadWaterTilt(event.values[0],event.values[1],view.display?.rotation ?: Surface.ROTATION_0)
                    target+=(next-target)*.20f
                }
            }
            if(sensor!=null) manager?.registerListener(listener,sensor,SensorManager.SENSOR_DELAY_GAME)
            try {
                var previous=withFrameNanos { it }
                while(true) {
                    val now=withFrameNanos { it }
                    val elapsed=now-previous
                    if(elapsed<30_000_000L) continue
                    previous=now
                    motion.advance((elapsed/1e9f).coerceAtMost(.06f),target)
                }
            } finally { manager?.unregisterListener(listener) }
        }
    }
    return motion
}

private data class WaterBubble(val x:Float,val phase:Float,val radius:Float,val speed:Float)

@Composable internal fun UnreadCardWater(motion:UnreadWaterMotion?,filled:Boolean,seed:Int,accent:Color,modifier:Modifier=Modifier) {
    val timing=remember(seed) { Random(seed).nextInt(0,181) }
    val level by animateFloatAsState(if(filled) 1f else 0f,
        tween(if(filled) 480+timing else 290+timing/2),label="Unread water level")
    if(motion==null) return
    val bubbles=remember(seed) {
        val random=Random(seed)
        List(10) { WaterBubble(.08f+random.nextFloat()*.84f,random.nextFloat(),.6f+random.nextFloat()*1.7f,.13f+random.nextFloat()*.20f) }
    }
    Box(modifier.drawWithCache {
        val water=Path()
        val surface=Path()
        val reflection=Path()
        val body=lerp(Color(0xFF1E9ABD),accent,.26f)
        val glint=lerp(Color(0xFFB2F6FF),accent,.2f)
        val fill=Brush.verticalGradient(0f to glint.copy(alpha=.21f),.54f to body.copy(alpha=.28f),1f to body.copy(alpha=.42f),endY=size.height)
        val highlight=Brush.horizontalGradient(listOf(Color.Transparent,glint.copy(alpha=.55f),glint.copy(alpha=.83f),Color.Transparent),endX=size.width)
        val streak=Brush.horizontalGradient(listOf(Color.Transparent,glint.copy(alpha=.36f),Color.Transparent),endX=size.width)
        val stroke=Stroke(1.dp.toPx())
        val bubbleStroke=Stroke(.62.dp.toPx())
        val phase=seed.and(255)*.19f
        onDrawBehind {
            val amount=level
            if(amount<=0f || size.height<=0f) return@onDrawBehind
            val frame=motion.delayedFrame(timing/1000f)
            val slope=frame.tilt*.98f
            // Compensate for water clipped by the upper edge at steep angles.
            val overflow=(abs(slope)*.5f-1f/3f).coerceAtLeast(0f)
            val correction=overflow*overflow/abs(slope).coerceAtLeast(.1f)
            val base=size.height*(1f-amount*(2f/3f+correction))
            val amplitude=size.height*(.032f+.018f*frame.wave)*amount
            val tilt=slope*size.height*amount
            fun boundary(x:Float):Float = base+(x-.5f)*tilt+amplitude*(
                sin(x*2f*PI.toFloat()+frame.time*2.2f+phase)+.42f*sin(x*5f*PI.toFloat()-frame.time*2.9f))
            surface.reset()
            water.reset()
            reflection.reset()
            for(segment in 0..28) {
                val x=segment/28f
                val y=boundary(x)
                val px=x*size.width
                val reflected=y+size.height*(.12f+.07f*sin(x*11f-frame.time*2.8f+phase))
                if(segment==0) {
                    surface.moveTo(px,y)
                    water.moveTo(px,y)
                    reflection.moveTo(px,reflected)
                } else {
                    surface.lineTo(px,y)
                    water.lineTo(px,y)
                    reflection.lineTo(px,reflected)
                }
            }
            water.lineTo(size.width,size.height)
            water.lineTo(0f,size.height)
            water.close()
            drawPath(water,fill,alpha=amount)
            drawPath(surface,highlight,alpha=amount,style=stroke)
            clipPath(water) {
                drawPath(reflection,streak,alpha=amount,style=stroke)
                for(bubble in bubbles) {
                    val life=(bubble.phase+frame.time*bubble.speed)%1f
                    val x=(bubble.x+sin(life*7f+phase)*.021f+frame.tilt*life*.04f).coerceIn(.02f,.98f)
                    val top=boundary(x)
                    val y=size.height-(size.height-top)*life
                    val opacity=minOf(life*7f,(1f-life)*6f,1f)*amount
                    val position=Offset(size.width*x,y)
                    val radius=bubble.radius.dp.toPx()*(.65f+.35f*life)
                    drawCircle(glint.copy(alpha=opacity*.13f),radius,position)
                    drawCircle(glint.copy(alpha=opacity*.53f),radius,position,style=bubbleStroke)
                }
            }
        }
    })
}
