package app.submarine.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

internal val ComposerActionTargetSize=48.dp
internal val ComposerActionBottomInset=4.dp

internal enum class ComposerActionGlyph { SEND, VIDEO, VOICE, RADIO }

@Composable
internal fun ComposerActionFace(glyph:ComposerActionGlyph,pressed:Boolean,enabled:Boolean,loading:Boolean=false,description:String?=null,recording:Boolean=false) {
    val colors=MaterialTheme.colorScheme
    val accent by animateColorAsState(when {
        !enabled -> Color(0xff777d83)
        recording -> colors.error
        else -> colors.primary
    },tween(200),label="Composer button fill")
    val ink by animateColorAsState(when {
        !enabled -> Color(0xffededed)
        recording -> colors.onError
        else -> colors.onPrimary
    },tween(200),label="Composer button ink")
    val pressScale by animateFloatAsState(if(pressed && enabled) .90f else 1f,
        tween(if(pressed) 90 else 160),label="Composer button press")
    Box(Modifier.size(44.dp).graphicsLayer {
        scaleX=pressScale
        scaleY=pressScale
    }.then(if(description==null) Modifier else Modifier.semantics { contentDescription=description }),
        contentAlignment=Alignment.Center) {
        Canvas(Modifier.matchParentSize()) {
            val rim=1.dp.toPx()
            val radius=(size.minDimension-rim)/2f
            val underside=if(accent.luminance()>.33f) .22f else .32f
            drawCircle(Brush.verticalGradient(
                0f to lerp(accent,Color.White,if(pressed) .12f else .25f),
                .54f to accent,
                1f to lerp(accent,Color.Black,underside)
            ),radius)
            drawCircle(Brush.radialGradient(
                listOf(Color.White.copy(alpha=if(pressed) .08f else .2f),Color.Transparent),
                center=Offset(size.width*.31f,size.height*.19f),radius=size.minDimension*.65f
            ),radius)
            drawCircle(Brush.verticalGradient(listOf(Color.White.copy(alpha=.46f),Color.Black.copy(alpha=.26f))),
                radius,style=Stroke(rim))
            drawCircle(Color.White.copy(alpha=.12f),radius-rim,style=Stroke(rim*.6f))
        }
        if(loading) CircularProgressIndicator(Modifier.size(22.dp),color=ink,strokeWidth=2.dp)
        else AnimatedContent(glyph,contentAlignment=Alignment.Center,transitionSpec={
            val fade=tween<Float>(240,easing=FastOutSlowInEasing)
            ((fadeIn(fade)+scaleIn(fade,initialScale=.96f)) togetherWith
                (fadeOut(fade)+scaleOut(fade,targetScale=.96f))).using(SizeTransform(clip=false))
        },label="Composer action glyph") { mark ->
            ComposerMark(mark,ink,Modifier.size(26.dp))
        }
    }
}

@Composable
internal fun ComposerMark(glyph:ComposerActionGlyph,ink:Color,modifier:Modifier=Modifier) {
    val mirror=glyph==ComposerActionGlyph.SEND && LocalLayoutDirection.current==LayoutDirection.Rtl
    Canvas(modifier.graphicsLayer { if(mirror) scaleX=-1f }) {
        scale(size.width/24f,size.height/24f,pivot=Offset.Zero) {
            val outline=Stroke(2.2f,cap=StrokeCap.Round,join=StrokeJoin.Round)
            when(glyph) {
                ComposerActionGlyph.SEND -> {
                    val arrow=Path().apply {
                        moveTo(7f,17f); lineTo(18f,6f); lineTo(18f,12f)
                        moveTo(18f,6f); lineTo(12f,6f)
                    }
                    drawPath(arrow,ink,style=Stroke(2.65f,cap=StrokeCap.Round,join=StrokeJoin.Round))
                    drawLine(ink.copy(alpha=.74f),Offset(5f,14f),Offset(9f,10f),2f,StrokeCap.Round)
                    drawLine(ink.copy(alpha=.74f),Offset(11f,19f),Offset(15f,15f),2f,StrokeCap.Round)
                }
                ComposerActionGlyph.VIDEO -> {
                    drawCircle(ink,9.2f,Offset(12f,12f),style=outline)
                    drawRoundRect(ink,Offset(6.7f,9f),Size(7.8f,6f),CornerRadius(1.5f))
                    drawPath(Path().apply {
                        moveTo(13.5f,11.1f); lineTo(17.4f,9f)
                        lineTo(17.4f,15f); lineTo(13.5f,12.9f); close()
                    },ink)
                }
                ComposerActionGlyph.VOICE -> {
                    drawRoundRect(ink,Offset(9.4f,3.8f),Size(5.2f,9.7f),CornerRadius(2.6f))
                    drawPath(Path().apply {
                        moveTo(6.7f,10.8f); lineTo(6.7f,12.3f)
                        cubicTo(6.7f,18.1f,17.3f,18.1f,17.3f,12.3f); lineTo(17.3f,10.8f)
                        moveTo(12f,16.7f); lineTo(12f,20.2f)
                        moveTo(9f,20.2f); lineTo(15f,20.2f)
                    },ink,style=outline)
                }
                ComposerActionGlyph.RADIO -> {
                    drawCircle(ink,1.8f,Offset(12f,11.3f))
                    drawArc(ink,138f,84f,false,Offset(7.5f,6.8f),Size(9f,9f),style=outline)
                    drawArc(ink,-42f,84f,false,Offset(7.5f,6.8f),Size(9f,9f),style=outline)
                    drawArc(ink,140f,80f,false,Offset(4f,3.3f),Size(16f,16f),style=outline)
                    drawArc(ink,-40f,80f,false,Offset(4f,3.3f),Size(16f,16f),style=outline)
                    drawLine(ink,Offset(12f,16.1f),Offset(12f,20f),2.2f,StrokeCap.Round)
                }
            }
        }
    }
}
