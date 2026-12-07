package app.submarine.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlin.math.sin

@Composable internal fun WelcomeOcean() {
    val life=LocalLifecycleOwner.current.lifecycle
    val phase=remember { Animatable(0f) }
    LaunchedEffect(life) {
        life.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            phase.animateTo(1f,infiniteRepeatable(tween(6500,easing=LinearEasing)))
        }
    }
    Box(Modifier.fillMaxWidth().aspectRatio(1.85f).clip(RoundedCornerShape(28.dp))
        .background(Brush.verticalGradient(listOf(Color(0xff226478),Color(0xff123f52),Color(0xff0a2638))))) {
        Canvas(Modifier.fillMaxSize()) {
            val w=size.width
            val h=size.height
            val mint=Color(0xffa3e7d9)
            val center=Offset(w*.63f,h*.54f)
            for(i in 1..4) drawCircle(mint.copy(alpha=.10f),h*(.19f*i),center,style=Stroke(1.dp.toPx()))
            fun ridge(base:Float,amplitude:Float,color:Color,shift:Double) {
                val path=Path().apply {
                    moveTo(0f,h)
                    for(i in 0..60) {
                        val x=i/60f
                        lineTo(x*w,h*(base+amplitude*(sin(x*8+shift)+.45*sin(x*15+shift)).toFloat()))
                    }
                    lineTo(w,h);close()
                }
                drawPath(path,color)
            }
            ridge(.78f,.075f,Color(0xff215969),1.0)
            ridge(.89f,.085f,Color(0xff124253),4.0)
            ridge(.96f,.055f,Color(0xff0b3142),2.0)
            val cycle=phase.value
            val bob=sin(cycle*Math.PI*2).toFloat()
            val scale=minOf(w/116f,h/70f)
            val x=center.x-36*scale
            val y=center.y-23*scale+bob*scale
            for(i in 0..6) {
                val t=(i/7f+cycle)%1f
                drawCircle(mint.copy(alpha=.45f*(1-t)),scale*(.5f+t*.6f),
                    Offset(x+3*scale-t*22*scale,y+(25-9*t*t)*scale))
            }
            withTransform({
                translate(x,y)
                scale(scale,scale,Offset.Zero)
                rotate(2.2f*bob,Offset(37f,25f))
            }) {
                drawRoundedSubmarine((cycle*2*Math.PI).toFloat(),.8f)
            }
        }
        Row(Modifier.align(Alignment.TopStart).padding(start=20.dp,top=14.dp),verticalAlignment=Alignment.Bottom) {
            Text("submarine",style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.Bold,color=Color.White)
            Text(".",style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.Bold,color=Color(0xff93e8cb))
        }
    }
}
