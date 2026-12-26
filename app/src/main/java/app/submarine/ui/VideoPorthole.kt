package app.submarine.ui

import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.drawscope.Stroke
import app.submarine.core.VideoPortholeStyle
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

@Composable internal fun VideoPorthole(style: VideoPortholeStyle, modifier: Modifier, tint:Int=-1) {
    val accent=portholeAccent(tint)
    val rimColor=lerp(if(style==VideoPortholeStyle.MATTE) Color(0xff26343b) else Color(0xff37464d),accent,.58f)
    val innerEdge=lerp(Color(0xff83979e),accent,.46f)
    val outerEdge=lerp(Color(0xffd0dbe0),accent,.38f)
    val groove=lerp(Color(0xff18262d),accent,.27f)
    val boltFace=lerp(Color(0xffaebdc3),accent,.43f)
    val boltGlint=lerp(Color(0xffedf2f4),accent,.25f)
    Canvas(modifier) {
        val radius = size.minDimension / 2f
        val rim = radius * style.rimFraction
        drawCircle(rimColor,radius - rim / 2f, style = Stroke(rim))
        drawCircle(outerEdge, radius - radius * .012f, style = Stroke(radius * .014f))
        drawCircle(innerEdge, radius - rim, style = Stroke(radius * .013f))
        if (style == VideoPortholeStyle.DOUBLE) {
            drawCircle(outerEdge, radius - rim * .28f, style = Stroke(radius * .012f))
            drawCircle(groove, radius - rim * .67f, style = Stroke(radius * .016f))
        }
        val bolt = radius * style.boltFraction
        val boltOrbit = radius - rim * .5f
        repeat(style.bolts) { index ->
            val angle = 2 * PI * index / style.bolts - PI / 2
            val point = center + Offset((cos(angle) * boltOrbit).toFloat(), (sin(angle) * boltOrbit).toFloat())
            drawCircle(groove, bolt * 1.24f, point + Offset(0f,bolt * .20f))
            drawCircle(boltFace, bolt, point)
            drawCircle(boltGlint, bolt * .85f, point, style = Stroke(bolt * .23f))
            if (style != VideoPortholeStyle.DOUBLE) {
                drawLine(groove,point + Offset(-bolt*.55f,bolt*.18f),
                    point + Offset(bolt*.55f,-bolt*.18f),bolt*.23f,StrokeCap.Round)
            }
        }
    }
}

@Composable internal fun portholeAccent(tint:Int):Color {
    val primary=MaterialTheme.colorScheme.primary
    return if(tint in 0..0xffffff) lerp(primary,Color(tint or 0xff000000.toInt()),.76f) else primary
}
