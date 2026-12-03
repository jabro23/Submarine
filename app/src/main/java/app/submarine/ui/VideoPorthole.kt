package app.submarine.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import app.submarine.core.VideoPortholeStyle
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

@Composable internal fun VideoPorthole(style: VideoPortholeStyle, modifier: Modifier) {
    Canvas(modifier) {
        val radius = size.minDimension / 2f
        val rim = radius * style.rimFraction
        drawCircle(if (style == VideoPortholeStyle.MATTE) Color(0xff324653) else Color(0xff4c626e),
            radius - rim / 2f, style = Stroke(rim))
        drawCircle(Color(0xffa6c1ca), radius - radius * .012f, style = Stroke(radius * .014f))
        drawCircle(Color(0xff80a6b0), radius - rim, style = Stroke(radius * .013f))
        if (style == VideoPortholeStyle.DOUBLE) {
            drawCircle(Color(0xff9eb8c2), radius - rim * .28f, style = Stroke(radius * .012f))
            drawCircle(Color(0xff263b48), radius - rim * .67f, style = Stroke(radius * .016f))
        }
        val bolt = radius * style.boltFraction
        val boltOrbit = radius - rim * .5f
        repeat(style.bolts) { index ->
            val angle = 2 * PI * index / style.bolts - PI / 2
            val point = center + Offset((cos(angle) * boltOrbit).toFloat(), (sin(angle) * boltOrbit).toFloat())
            drawCircle(Color(0xff15242d), bolt * 1.24f, point + Offset(0f,bolt * .20f))
            drawCircle(Color(0xffa8b7bc), bolt, point)
            drawCircle(Color(0xffd8e6e9), bolt * .85f, point, style = Stroke(bolt * .23f))
            if (style != VideoPortholeStyle.DOUBLE) {
                drawLine(Color(0xff41535d),point + Offset(-bolt*.55f,bolt*.18f),
                    point + Offset(bolt*.55f,-bolt*.18f),bolt*.23f,StrokeCap.Round)
            }
        }
    }
}
