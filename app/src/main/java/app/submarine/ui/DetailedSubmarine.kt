package app.submarine.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.*

internal fun DrawScope.drawDetailedSubmarine(
    travel: Float, depth: Float, light: Float, far: ImageBitmap, near: ImageBitmap
) {
    val unit = size.minDimension / 120f
    val angle = travel * 2f * PI.toFloat()
    withTransform({
        translate((size.width - 120 * unit) / 2, (size.height - 120 * unit) / 2)
        scale(unit, unit, Offset.Zero)
    }) {
        fun rect(x: Float, y: Float, w: Float, h: Float, color: Color) =
            drawRect(color, Offset(x,y), Size(w,h))

        val waterline = 55f - 70f * depth
        rect(0f,0f,120f,120f,Color(0xff86cdf1))
        val top = max(0f,waterline)
        val water = Brush.verticalGradient(listOf(
            lerp(Color(0xff307e92),Color(0xff16414e), depth),
            lerp(Color(0xff235e72),Color(0xff091e29), depth)
        ), top, 120f)
        drawRect(water, Offset(0f,top), Size(120f,120f-top))
        if (waterline > 16) for (i in 0..3) {
            val x = i * 42f - travel * 42 - 4
            rect(x,waterline-19,17f,2f,Color(0xffbce5f5))
            rect(x+5,waterline-21,8f,3f,Color(0xffbce5f5))
        }
        fun seabed(sheet: ImageBitmap, y: Int) {
            if (y >= 120) return
            val width = sheet.width
            val tile = IntSize(width,64)
            val frame = (travel * 12).toInt() % 12
            var x = -(travel * width).roundToInt()
            while (x < 120) {
                drawImage(sheet,IntOffset(0,frame*64),tile,IntOffset(x,y),tile,filterQuality=FilterQuality.None)
                x += width
            }
            if (y+64 < 120) rect(0f,(y+64).toFloat(),120f,(120-y-64).toFloat(),Color(0xff12373f))
        }
        seabed(far, (49 + (1-depth)*80).roundToInt())
        seabed(near, (66 + (1-depth)*85).roundToInt())
        val x = 25f + round(3 * sin(angle))
        val y = 28f + round(4 * depth + 1.5f * sin(2 * angle))
        if (light > 0f) for (i in 0..7) {
            rect(x+54+i*5,y+24-i,5f,4f+2*i,Color(0xffffdb83).copy(alpha=light*(.23f-.025f*i)))
        }
        drawPixelSubmarine(1f,x,y,light,3+(12*abs(cos(10*angle))).roundToInt())
        for (i in 0..11) {
            val t = (2*travel+i*.217f)%1
            val wake = i < 6
            val bx = if (wake) x+3-28*t else ((i*27f-60*travel+60+sin(t*6.283f)*2)%60)+(i%2)*60
            val by = if (wake) max(waterline+4,y+27)-11*t*t+sin(2*angle+i) else 114-75*t
            if (by <= waterline+1) continue
            val opacity = minOf(1f,t*8,(1-t)*8, (by-waterline-1)/4)*.72f
            drawCircle(Color(0xffb5e8e8).copy(alpha=opacity),if(i%3==0) 1.8f else .9f,
                Offset(round(bx),round(by)),style=Stroke(.8f))
        }
        if (waterline >= 0) for (i in -1..9) {
            val xx = i*15f - (travel*4%1)*15
            rect(xx,waterline+sin(i*PI.toFloat()/2+angle*3),8f,1f,Color(0xffb4e5ed))
        }
    }
}
