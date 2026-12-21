package app.submarine.port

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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.lerp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

@Composable internal fun WelcomeOcean() {
    val phase=remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        phase.animateTo(1f, infiniteRepeatable(tween(6500, easing = LinearEasing)))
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
            val bob=sin(cycle*PI*2).toFloat()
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
                drawRoundedSubmarine((cycle*2*PI).toFloat(),.8f)
            }
        }
        Row(Modifier.align(Alignment.TopStart).padding(start=20.dp,top=14.dp),verticalAlignment=Alignment.Bottom) {
            Text("submarine",style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.Bold,color=Color.White)
            Text(".",style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.Bold,color=Color(0xff93e8cb))
        }
    }
}

private fun roundedPorthole(port:Int)=Offset(26f+13f*port,26f)
private val hullPaint=Brush.verticalGradient(
    0f to Color(0xFFFFE08D),.32f to Color(0xFFEFB84E),.68f to Color(0xFFBC7027),
    1f to Color(0xFF77411F),startY=17f,endY=37f)
private val towerPaint=Brush.horizontalGradient(
    listOf(Color(0xFF95501F),Color(0xFFFFDA76),Color(0xFFBA742A)),startX=26f,endX=47f)
private val beamPaint=Brush.horizontalGradient(
    listOf(Color(0x66FFE2A0),Color.Transparent),startX=63f,endX=102f)
private val beamShape=Path().apply {
    moveTo(64f,24f)
    lineTo(103f,12f)
    lineTo(103f,42f)
    lineTo(64f,30f)
    close()
}

internal fun DrawScope.drawRoundedSubmarine(angle:Float,light:Float) {
    if(light>0f) drawPath(beamShape,beamPaint,alpha=light)
    val propellerHeight=4f+13f*abs(cos(angle*10f))
    drawOval(Color(0xFFB36B30),Offset(5f,27f-propellerHeight/2),Size(4.5f,propellerHeight))
    drawRoundRect(Color(0xFF925020),Offset(8f,25f),Size(8f,4f),CornerRadius(2f))
    drawRoundRect(towerPaint,Offset(26f,10f),Size(21f,13f),CornerRadius(4f))
    drawLine(Color(0xFFCE8E36),Offset(34f,11f),Offset(34f,5f),2.6f,StrokeCap.Round)
    drawLine(Color(0xFFF9C65D),Offset(34f,5f),Offset(40f,5f),2.6f,StrokeCap.Round)

    val hull=Size(55f,20f)
    val origin=Offset(11f,17f)
    drawRoundRect(hullPaint,origin,hull,CornerRadius(10f))
    drawRoundRect(Color(0xAAFFD87D),origin,hull,CornerRadius(10f),style=Stroke(.65f))
    drawLine(Color(0x80FFF3B5),Offset(21f,19f),Offset(53f,19f),1.2f,StrokeCap.Round)
    drawArc(Color(0x65FFE4A0),-72f,143f,false,Offset(50f,19f),Size(13f,16f),style=Stroke(.8f))
    val glassColor=lerp(Color(0xFF235362),Color(0xFFFAD179),light)
    for (port in 0..2) {
        val center=roundedPorthole(port)
        drawCircle(Color(0xFF794321),5.2f,center)
        drawCircle(Color(0xFFF9D68B),4.6f,center)
        drawCircle(glassColor,3.7f,center)
        drawArc(Color(0xAADDFAFA),198f,92f,false,center-Offset(2.4f,2.4f),Size(4.8f,4.8f),style=Stroke(.75f))
    }
    drawCircle(lerp(Color(0xFF794B32),Color(0xFFFFF0BE),light),1.65f,Offset(64.5f,26.8f))
}
