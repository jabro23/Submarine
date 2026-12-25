package app.submarine.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import kotlin.math.*

private fun DrawScope.sparkle(point:Offset,r:Float,color:Color,alpha:Float) {
    val star=Path().apply {
        moveTo(point.x,point.y-r)
        for(i in 1..8) {
            val angle=i*PI.toFloat()/4f
            val radius=if(i%2==0) r else r*.28f
            lineTo(point.x+sin(angle)*radius,point.y-cos(angle)*radius)
        }
        close()
    }
    drawPath(star,color,alpha=alpha)
}

internal fun DrawScope.drawCharacterPlay(gesture:Gesture,phase:Float,accent:Color) {
    val unit=size.minDimension
    val time=phase*2f*PI.toFloat()
    val light=Color(0xffffdf7b)
    fun at(x:Float,y:Float)=Offset(x*unit,y*unit)
    when(gesture) {
        Gesture.YOYO,Gesture.CATCH -> {
            val hand=at(.85f,.44f)
            val loop=phase*3f
            val down=if(gesture==Gesture.CATCH) 1f-phase else sin(PI.toFloat()*(loop%1f)).coerceAtLeast(0f)
            val point=hand+at(-.08f*down+.04f*sin(time*3f)*down,.42f*down)
            val radius=unit*.054f
            drawLine(Color(0xff30303a),hand,point,unit*.013f)
            drawLine(Color.White,hand,point,unit*.006f)
            drawCircle(Color(0xff442742),radius,point)
            drawCircle(Color(0xffff577e),radius*.88f,point)
            drawCircle(Color.White,radius*.61f,point,style=Stroke(radius*.13f))
            val spin=time*12f
            val line=Offset(cos(spin),sin(spin))*radius*.58f
            drawLine(Color.White,point-line,point+line,radius*.16f)
            drawCircle(light,radius*.22f,point)
            if(gesture==Gesture.CATCH && phase>.7f) sparkle(hand-Offset(.03f*unit,.08f*unit),radius,light,1f-phase)
        }
        Gesture.FIREFLY -> {
            val point=at(.5f+.36f*cos(time*1.5f),.31f+.19f*sin(time*2f))
            val radius=unit*(.07f+.025f*sin(time*7f))
            drawCircle(Brush.radialGradient(listOf(light,light.copy(alpha=.45f),Color.Transparent),point,radius),
                radius,point)
            drawCircle(Color.White,unit*.016f,point)
            for(i in 1..4) {
                val past=time-i*.12f
                sparkle(at(.5f+.36f*cos(past*1.5f),.31f+.19f*sin(past*2f)),unit*.016f,light,1f-i*.2f)
            }
        }
        Gesture.STARS -> {
            for(i in 0..5) {
                val x=.14f+.14f*i
                val y=.14f+.08f*sin(i*1.7f)
                val intensity=.5f+.5f*sin(time*2f+i)
                sparkle(at(x,y),unit*(.015f+.03f*intensity),if(i%2==0) light else Color.White,intensity)
            }
        }
        Gesture.BUBBLES -> {
            for(i in 0..5) {
                val up=(phase*1.6f+i*.21f)%1f
                val point=at(.64f+.23f*sin(time+i),.64f-.52f*up)
                val radius=unit*(.022f+.035f*up)
                drawCircle(Color(0xff97e8ff),radius,point,alpha=.72f*(1f-up),style=Stroke(unit*.008f))
                drawCircle(Color.White,radius*.21f,point-Offset(radius*.32f,radius*.38f),alpha=1f-up)
            }
        }
        Gesture.JUGGLE -> {
            val balls=listOf(light,Color(0xffff83a8),Color(0xff83e4ec))
            for(i in balls.indices) {
                val f=(phase*2f+i/3f)%1f
                val point=at(.17f+.66f*f,.49f-.42f*4f*f*(1f-f))
                drawCircle(balls[i],unit*.045f,point)
                drawCircle(Color.White,unit*.014f,point-Offset(unit*.014f,unit*.014f))
            }
        }
        Gesture.RIBBON -> {
            val ribbon=Path()
            for(i in 0..22) {
                val f=i/22f
                val point=at(.5f+.42f*cos(time*2f-f*3.2f),.41f+.30f*sin(time*2f-f*4.2f))
                if(i==0) ribbon.moveTo(point.x,point.y) else ribbon.lineTo(point.x,point.y)
            }
            drawPath(ribbon,accent,style=Stroke(unit*.023f))
            drawPath(ribbon,Color.White,alpha=.72f,style=Stroke(unit*.009f))
        }
        Gesture.FLOWER -> {
            val size=unit*.038f*sin(phase*PI.toFloat())
            val center=at(.80f,.37f-.16f*phase)
            for(i in 0..4) {
                val angle=i*PI.toFloat()*.4f+time
                drawCircle(Color(0xffff9cc6),size,center+Offset(cos(angle),sin(angle))*size*1.35f)
            }
            drawCircle(light,size*.85f,center)
            sparkle(center-Offset(0f,unit*.11f),size*.75f,Color.White,.9f)
        }
        Gesture.CHEER -> {
            for(i in 0..12) {
                val f=(phase+i*.11f)%1f
                val point=at(.12f+.76f*(i%7)/6f,.06f+.84f*f)
                val color=when(i%3) { 0 -> light; 1 -> accent; else -> Color(0xffff92b4) }
                val direction=Offset(cos(time+i),sin(time+i))*unit*.025f
                drawLine(color,point,point+direction,unit*.015f,alpha=sin(f*PI.toFloat()))
            }
        }
        else -> Unit
    }
}
