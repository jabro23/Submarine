package app.submarine.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.*

internal fun DrawScope.drawDetailedSubmarine(
    travel: Float, depth: Float, light: Float, far: ImageBitmap, near: ImageBitmap,
    compact: Boolean = false,rounded:Boolean=false,bubblePhase:Float=0f,bubbleOpacity:Float=0f
) {
    val unit = size.minDimension / 120f
    val motion = if(compact) (travel*5)%1f else travel
    val angle = motion * 2f * PI.toFloat()
    withTransform({
        translate((size.width - 120 * unit) / 2, (size.height - 120 * unit) / 2)
        scale(unit, unit, Offset.Zero)
    }) {
        fun rect(x: Float, y: Float, w: Float, h: Float, color: Color) =
            drawRect(color, Offset(x,y), Size(w,h))

        val waterline = 55f - 70f * depth
        if(rounded) drawRect(skyPaint,size=Size(120f,120f))
        else rect(0f,0f,120f,120f,Color(0xff86cdf1))
        val top = max(0f,waterline)
        val water = Brush.verticalGradient(listOf(
            lerp(Color(0xff307e92),Color(0xff16414e), depth),
            lerp(Color(0xff235e72),Color(0xff091e29), depth)
        ), top, 120f)
        fun waveAt(x:Float):Float = waterline +
            1.65f*sin(x*.13f-angle) + .55f*sin(x*.28f+2*angle)
        val surface=if(rounded && waterline>=-3f) Path().apply {
            moveTo(-3f,waveAt(-3f))
            for(x in 0..123 step 3) lineTo(x.toFloat(),waveAt(x.toFloat()))
        } else null
        if(surface!=null) {
            val waterShape=Path().apply {
                addPath(surface)
                lineTo(123f,120f)
                lineTo(-3f,120f)
                close()
            }
            drawPath(waterShape,water)
        } else {
            drawRect(water,Offset(0f,top),Size(120f,120f-top))
        }
        if (waterline > 16) for (i in 0..3) {
            val x = i * 42f - motion * 42 - 4
            if(rounded) {
                drawRoundRect(Color(0x9DEBFCFF),Offset(x,waterline-20f),Size(18f,4f),CornerRadius(2f))
                drawOval(Color(0x9DEBFCFF),Offset(x+5f,waterline-23f),Size(10f,6f))
            } else {
                rect(x,waterline-19,17f,2f,Color(0xffbce5f5))
                rect(x+5,waterline-21,8f,3f,Color(0xffbce5f5))
            }
        }
        fun seabed(sheet: ImageBitmap, y: Int, driftRate: Int, swayRate: Int) {
            if (y >= 120) return
            val width = sheet.width
            val tile = IntSize(width,64)
            val frameCount = sheet.height/tile.height
            val framePosition = travel*(if(compact) swayRate else 1)*frameCount
            val frame = framePosition.toInt()%frameCount
            val drift = if(compact) (travel*driftRate%1f)*width else (travel*width).roundToInt().toFloat()
            val blend = if(compact) framePosition-framePosition.toInt() else 0f
            translate(left=-drift) {
                var x=0
                while(x<120+drift) {
                    fun tileFrame(index: Int, alpha: Float) {
                        drawImage(sheet,IntOffset(0,index*tile.height),tile,IntOffset(x,y),tile,
                            alpha=alpha,filterQuality=if(compact) FilterQuality.Low else FilterQuality.None)
                    }
                    tileFrame(frame,1f-blend)
                    if(blend>0f) tileFrame((frame+1)%frameCount,blend)
                    x+=width
                }
            }
            if (y+64 < 120) rect(0f,(y+64).toFloat(),120f,(120-y-64).toFloat(),Color(0xff12373f))
        }
        seabed(far, (49 + (1-depth)*80).roundToInt(),2,3)
        seabed(near, (66 + (1-depth)*85).roundToInt(),3,4)
        val offsetX=3*sin(angle)
        val offsetY=4*depth+1.5f*sin(2*angle)
        val x = 25f + if(compact || rounded) offsetX else round(offsetX)
        val y = 28f + if(compact || rounded) offsetY else round(offsetY)
        val tilt=2.2f*sin(2*angle)+5f*depth*(1f-depth)
        if(rounded) {
            withTransform({
                translate(x,y)
                rotate(tilt,hullPivot)
            }) {
                drawRoundedSubmarine(angle,light)
            }
        } else {
            if(light>0f) for(i in 0..7) {
                rect(x+54+i*5,y+24-i,5f,4f+2*i,Color(0xffffdb83).copy(alpha=light*(.23f-.025f*i)))
            }
            drawPixelSubmarine(1f,x,y,light,3+(12*abs(cos(10*angle))).roundToInt())
        }
        for (i in 0..11) {
            val t = (2*motion+i*.217f)%1
            val wake = i < 6
            val bx = if (wake) x+3-28*t else ((i*27f-60*motion+60+sin(t*6.283f)*2)%60)+(i%2)*60
            val by = if (wake) max(waterline+4,y+27)-11*t*t+sin(2*angle+i) else 114-75*t
            if (by <= waterline+1) continue
            val opacity = minOf(1f,t*8,(1-t)*8, (by-waterline-1)/4)*.72f
            drawCircle(Color(0xffb5e8e8).copy(alpha=opacity),if(i%3==0) 1.8f else .9f,
                if(compact || rounded) Offset(bx,by) else Offset(round(bx),round(by)),style=Stroke(.8f))
        }
        if(surface!=null) {
            val opacity=((waterline+3f)/6f).coerceIn(0f,1f)
            translate(top=1.35f) {
                drawPath(surface,Color(0xFF72C2CF),alpha=.42f*opacity,style=Stroke(1.7f))
            }
            drawPath(surface,Color(0xFFDBF5F2),alpha=.76f*opacity,style=Stroke(1.05f))

            val wakeAlpha=(1f-depth*4f).coerceIn(0f,1f)
            if(wakeAlpha>0f) {
                val stern=x+12f
                val foam=Path().apply {
                    moveTo(stern-27f,waveAt(stern-27f)+3.9f)
                    quadraticBezierTo(stern-11f,waveAt(stern-11f)+5.7f,stern,waveAt(stern)+.7f)
                    quadraticBezierTo(stern-9f,waveAt(stern-9f)+7.3f,stern-27f,waveAt(stern-27f)+3.9f)
                    close()
                }
                drawPath(foam,Color(0xFFDAFCF4),alpha=.52f*wakeAlpha)
            }
        } else if(!rounded && waterline>=0) for (i in -1..9) {
            val xx = i*15f - (motion*4%1)*15
            val yy=waterline+sin(i*PI.toFloat()/2+angle*3)
            rect(xx,yy,8f,1f,Color(0xffb4e5ed))
        }
        if(bubbleOpacity>0f) {
            val port=if(rounded) {
                val relative=roundedPorthole(2)-hullPivot
                val radians=tilt*PI.toFloat()/180f
                hullPivot+Offset(relative.x*cos(radians)-relative.y*sin(radians),
                    relative.x*sin(radians)+relative.y*cos(radians))
            } else Offset(38.5f,26.5f)
            val origin=Offset(x,y)+port
            val bubbleTint=Color(0xffdcf6fc)
            repeat(14) { index ->
                val rise=(bubblePhase+index*.137f)%1f
                val spread=(index%5-2)*3.2f+sin((rise*1.6f+index*.21f)*PI).toFloat()*4f
                val center=origin+Offset(spread*rise,-(origin.y-4f)*rise)
                val fade=FastOutSlowInEasing.transform(minOf(1f,8f*rise,5f*(1f-rise)))
                val radius=(1.15f+(index%4)*.32f)*(.66f+.56f*rise)
                drawCircle(bubbleTint,radius,center,alpha=bubbleOpacity*fade*.91f,style=Stroke(radius*.28f))
                drawCircle(Color.White,radius*.23f,center-Offset(radius*.31f,radius*.30f),alpha=bubbleOpacity*fade*.64f)
            }
        }
    }
}

private val hullPivot=Offset(37f,25f)
private fun roundedPorthole(port:Int)=Offset(26f+13f*port,26f)

private val skyPaint=Brush.verticalGradient(
    listOf(Color(0xFF66B8E8),Color(0xFFD4F5F6)),startY=0f,endY=65f)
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
