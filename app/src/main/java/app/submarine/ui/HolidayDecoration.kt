package app.submarine.ui

import android.animation.ValueAnimator
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.*
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.unit.dp
import app.submarine.core.*
import java.time.LocalDate
import kotlinx.coroutines.delay
import kotlin.math.*
import kotlin.random.Random

internal fun holidayActive(mode: HolidayMode, date: LocalDate): Boolean = when (mode) {
    HolidayMode.OFF -> false
    HolidayMode.CUSTOM -> true
    HolidayMode.AUTO -> date.monthValue == 12 || date.monthValue == 1 && date.dayOfMonth <= 15
}

@Composable
private fun holidayVisible(mode: HolidayMode): Boolean {
    var date by remember { mutableStateOf(LocalDate.now()) }
    LaunchedEffect(mode) {
        if (mode == HolidayMode.AUTO) while (true) {
            date = LocalDate.now()
            delay(60_000)
        }
    }
    return holidayActive(mode, date)
}

@Composable
internal fun HolidaySnow(settings: HolidayAppearance, modifier: Modifier) {
    val active=holidayVisible(settings.mode)
    AnimatedVisibility(active && settings.snow && ValueAnimator.areAnimatorsEnabled(),modifier,
        enter=fadeIn(tween(420)),exit=fadeOut(tween(320))) {
        val flakes=remember {
            val random=Random(719)
            List(24) {
                Snowflake(random.nextFloat(),random.nextFloat(),random.nextInt(1,4),
                    .65f+random.nextFloat()*1.20f,.22f+random.nextFloat()*.50f)
            }
        }
        val phase=rememberInfiniteTransition(label="Snow").animateFloat(0f,1f,
            infiniteRepeatable(tween(24_000,easing=LinearEasing)),label="Fall")
        val dark=androidx.compose.material3.MaterialTheme.colorScheme.background.luminance()<.5f
        val color=if(dark) Color(0xFFE9F8FF) else Color(0xFF477591)
        Canvas(Modifier.fillMaxSize().graphicsLayer().clipToBounds()) {
            val drift=9.dp.toPx()
            val motion=phase.value
            for(flake in flakes) {
                val progress=(flake.offset+motion*flake.falls)%1f
                val opacity=(minOf(progress,1f-progress)*8f).coerceAtMost(1f)*flake.opacity
                val sway=sin((motion+flake.offset)*2f*PI.toFloat())*drift
                val center=Offset(size.width*flake.x+sway,size.height*progress)
                drawCircle(color,radius=flake.radius.dp.toPx(),center=center,alpha=opacity)
            }
        }
    }
}

private data class Snowflake(val x:Float,val offset:Float,val falls:Int,val radius:Float,val opacity:Float)

@Composable
internal fun ContactsGarland(settings:HolidayAppearance,scroll:LazyListState,modifier:Modifier=Modifier) {
    val distance=with(LocalDensity.current) { 64.dp.toPx() }
    val visibleFraction by remember(scroll,distance) { derivedStateOf {
        if(scroll.firstVisibleItemIndex!=0) 0f
        else (1f-scroll.firstVisibleItemScrollOffset/distance).coerceIn(0f,1f)
    } }
    val opacity by animateFloatAsState(visibleFraction,tween(160,easing=LinearOutSlowInEasing),label="Contacts garland")
    if(opacity>.001f || visibleFraction>0f) HolidayGarland(settings,modifier.graphicsLayer { alpha=opacity })
}

@Composable
internal fun HolidayGarland(settings: HolidayAppearance, modifier: Modifier=Modifier) {
    AnimatedVisibility(holidayVisible(settings.mode), modifier, enter = fadeIn(tween(260)), exit = fadeOut(tween(220))) {
        val motion = if (settings.mode == HolidayMode.AUTO) GarlandMotion.GLOW else settings.motion
        val style = if (settings.mode == HolidayMode.AUTO) GarlandStyle.COLOR else settings.style
        val phase = if (motion != GarlandMotion.STEADY && ValueAnimator.areAnimatorsEnabled()) {
            rememberInfiniteTransition(label = "Гирлянда").animateFloat(0f, 2f * PI.toFloat(),
                infiniteRepeatable(tween(if (motion == GarlandMotion.WAVE) 2400 else 3150, easing = LinearEasing)), label = "Свет")
        } else null
        val palette = listOf(Color(0xFF58D9FF), Color(0xFFFFB758), Color(0xFFFF6480), Color(0xFF68E3AD))
        Canvas(Modifier.fillMaxWidth().height(24.dp)) {
            val bulbs = (size.width / 15.dp.toPx()).toInt().coerceIn(8, 52)
            fun wire(x: Float): Float = size.height * (.45f + .14f * sin(x * 4f * PI.toFloat()))
            val line = Path().apply {
                moveTo(0f, wire(0f))
                for (i in 1..96) {
                    val x=i/96f
                    lineTo(size.width*x, wire(x))
                }
            }
            drawPath(line, Color(0xFF867F69).copy(alpha=.56f), style=Stroke(1.dp.toPx()))
            for (i in 0 until bulbs) {
                val spacing=listOf(.38f,.62f,.47f,.55f)
                val x=(i+spacing[i%spacing.size])/bulbs
                val color=when(style) {
                    GarlandStyle.WARM -> Color(0xFFFFD890)
                    GarlandStyle.COLOR -> palette[i%palette.size]
                    GarlandStyle.ICE -> Color(0xFF9AEAFF)
                }
                val shift=if(motion==GarlandMotion.WAVE) x*2f*PI.toFloat() else i*1.72f
                val glow=phase?.let { animation ->
                    val pulse=.5f+.5f*cos(animation.value-shift)
                    if(motion==GarlandMotion.WAVE) .16f+.84f*pulse.pow(4) else .26f+.74f*pulse
                } ?: .92f
                val anchor=Offset(x*size.width,wire(x))
                val swing=(if(i%3==0) -2.5.dp else if(i%3==1) 3.dp else 5.dp).toPx()
                val point=anchor+Offset(0f,swing)
                drawLine(Color(0xFF93816C),anchor,point,1.dp.toPx(),StrokeCap.Round)
                val halo=7.dp.toPx()
                drawCircle(Brush.radialGradient(listOf(color.copy(alpha=glow*.58f),color.copy(alpha=0f)),point,halo),halo,point)
                val dot=3.dp.toPx()
                if(style==GarlandStyle.ICE) {
                    drawLine(color,point-Offset(dot*1.35f,0f),point+Offset(dot*1.35f,0f),1.dp.toPx(),alpha=glow)
                    drawLine(color,point-Offset(0f,dot*1.35f),point+Offset(0f,dot*1.35f),1.dp.toPx(),alpha=glow)
                }
                if(style==GarlandStyle.COLOR) {
                    drawOval(color,point-Offset(dot,dot*1.15f),Size(dot*2,dot*2.3f),alpha=glow)
                } else drawCircle(color,dot,point,alpha=glow)
                drawCircle(Color.White,dot*.34f,point-Offset(dot*.22f,dot*.27f),alpha=glow*.85f)
            }
        }
    }
}

@Composable
internal fun SantaSubmarineHat(settings: HolidayAppearance, modifier: Modifier) {
    AnimatedVisibility(holidayVisible(settings.mode) && (settings.mode==HolidayMode.AUTO || settings.hat),modifier,
        enter=fadeIn(tween(260)),exit=fadeOut(tween(220))) {
        Canvas(Modifier.fillMaxSize()) {
            val x=size.width
            val y=size.height
            rotate(9f,pivot=Offset(x*.67f,y*.76f)) {
                val cap=Path().apply {
                    moveTo(x*.13f,y*.56f)
                    cubicTo(x*.22f,y*.42f,x*.32f,y*.14f,x*.51f,y*.13f)
                    cubicTo(x*.67f,y*.12f,x*.82f,y*.23f,x*.87f,y*.36f)
                    cubicTo(x*.94f,y*.51f,x*.91f,y*.68f,x*.92f,y*.84f)
                    lineTo(x*.79f,y*.86f)
                    cubicTo(x*.78f,y*.69f,x*.78f,y*.57f,x*.78f,y*.48f)
                    cubicTo(x*.75f,y*.61f,x*.72f,y*.71f,x*.67f,y*.77f)
                    close()
                }
                drawPath(cap,Brush.linearGradient(listOf(Color(0xFFFF4551),Color(0xFFE40825),Color(0xFF9B0A21)),
                    Offset(x*.31f,y*.26f),Offset(x*.89f,y*.72f)))
                clipPath(cap) {
                    val fold=Path().apply {
                        moveTo(x*.52f,y*.20f)
                        cubicTo(x*.76f,y*.27f,x*.76f,y*.41f,x*.78f,y*.58f)
                        cubicTo(x*.80f,y*.70f,x*.79f,y*.77f,x*.80f,y*.85f)
                        lineTo(x*.73f,y*.80f)
                        cubicTo(x*.69f,y*.61f,x*.75f,y*.41f,x*.52f,y*.20f)
                        close()
                    }
                    drawPath(fold,Brush.verticalGradient(listOf(Color(0x00940827),Color(0xAA8B0C24)),y*.22f,y*.79f))
                    drawOval(Brush.radialGradient(listOf(Color(0x66FF9586),Color(0x00FF9586)),Offset(x*.47f,y*.38f),x*.29f),
                        topLeft=Offset(x*.15f,y*.15f),size=Size(x*.68f,y*.55f))
                }
                val cuff=Path().apply {
                    moveTo(x*.13f,y*.54f)
                    cubicTo(x*.20f,y*.50f,x*.35f,y*.56f,x*.43f,y*.60f)
                    cubicTo(x*.53f,y*.64f,x*.62f,y*.69f,x*.70f,y*.75f)
                    cubicTo(x*.75f,y*.80f,x*.72f,y*.90f,x*.66f,y*.91f)
                    cubicTo(x*.60f,y*.90f,x*.51f,y*.81f,x*.43f,y*.77f)
                    cubicTo(x*.33f,y*.72f,x*.22f,y*.69f,x*.11f,y*.66f)
                    cubicTo(x*.03f,y*.64f,x*.06f,y*.57f,x*.13f,y*.54f)
                    close()
                }
                drawPath(cuff,Brush.linearGradient(listOf(Color(0xFFE4E7EA),Color.White,Color(0xFFC9D6E0)),
                    Offset(x*.34f,y*.52f),Offset(x*.21f,y*.79f)))
                val pom=Offset(x*.85f,y*.88f)
                val pomBrush=Brush.radialGradient(listOf(Color.White,Color(0xFFF7F7F5),Color(0xFFCED8E0)),
                    pom-Offset(x*.036f,y*.045f),y*.18f)
                drawCircle(pomBrush,y*.123f,pom)
                for(i in 0..8) {
                    val angle=i*2f*PI.toFloat()/9f
                    drawCircle(pomBrush,y*.035f,pom+Offset(cos(angle),sin(angle))*y*(.084f+.01f*(i%2)))
                }
            }
        }
    }
}
