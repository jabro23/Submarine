package app.submarine.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import app.submarine.R
import kotlinx.coroutines.delay
import kotlin.math.roundToInt
import kotlin.random.Random

internal data class PixelCatMacro(val visible:Boolean,val toggle:()->Unit)
internal val LocalPixelCatMacro=staticCompositionLocalOf<PixelCatMacro?> { null }

private enum class CatPose { WALK, RUN, WATCH, STRETCH, SLEEP, PURR }
private enum class CatGesture { PET, PLAY, NAP }

@Composable internal fun PixelCatOverlay(modifier:Modifier=Modifier) {
    val position=remember { Animatable(Offset(.17f,.68f),Offset.VectorConverter) }
    var pose by remember { mutableStateOf(CatPose.WATCH) }
    var facingRight by remember { mutableStateOf(true) }
    var gesture by remember { mutableStateOf<CatGesture?>(null) }
    var gestureId by remember { mutableIntStateOf(0) }
    val haptics=LocalHapticFeedback.current
    val interaction=remember { MutableInteractionSource() }
    val frame=rememberInfiniteTransition(label="Pixel cat").animateFloat(
        0f,1f,infiniteRepeatable(tween(1000,easing=LinearEasing),RepeatMode.Restart),label="Pixel cat cycle"
    )
    fun react(next:CatGesture) {
        gesture=next
        gestureId++
        haptics.performHapticFeedback(if(next==CatGesture.PET) HapticFeedbackType.TextHandleMove else HapticFeedbackType.LongPress)
    }

    LaunchedEffect(gestureId) {
        suspend fun move(target:Offset,fast:Boolean) {
            if(kotlin.math.abs(target.x-position.value.x)>.03f) facingRight=target.x>=position.value.x
            pose=if(fast) CatPose.RUN else CatPose.WALK
            val distance=(target-position.value).getDistance()
            val duration=(distance*if(fast) 1800 else 4800).roundToInt().coerceIn(450,4400)
            position.animateTo(target,tween(duration,easing=LinearEasing))
        }
        when(gesture) {
            CatGesture.PET -> { pose=CatPose.PURR; delay(2100) }
            CatGesture.PLAY -> {
                move(Offset(if(position.value.x<.5f) .88f else .12f,Random.nextFloat()*.52f+.22f),true)
                pose=CatPose.PURR
                delay(1100)
            }
            CatGesture.NAP -> { pose=CatPose.SLEEP; delay(9000) }
            null -> delay(600)
        }
        while(true) {
            move(Offset(Random.nextFloat()*.84f+.08f,Random.nextFloat()*.66f+.18f),false)
            when(Random.nextInt(5)) {
                0 -> { pose=CatPose.SLEEP; delay(5600) }
                1 -> { pose=CatPose.STRETCH; delay(1400) }
                else -> { pose=CatPose.WATCH; delay(1700) }
            }
        }
    }

    BoxWithConstraints(modifier.windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal=6.dp,vertical=8.dp)) {
        val catSize=minOf(68.dp,maxWidth,maxHeight)
        val travelX=(maxWidth-catSize).coerceAtLeast(0.dp)
        val travelY=(maxHeight-catSize).coerceAtLeast(0.dp)
        val petLabel=stringResource(R.string.pixel_cat_touch)
        val sleepLabel=stringResource(R.string.pixel_cat_sleep)
        Canvas(Modifier.offset {
            IntOffset((travelX*position.value.x).roundToPx(),(travelY*position.value.y).roundToPx())
        }.size(catSize).combinedClickable(
            interactionSource=interaction,indication=null,role=Role.Button,
            onClickLabel=petLabel,onLongClickLabel=sleepLabel,onClick={ react(CatGesture.PET) },
            onDoubleClick={ react(CatGesture.PLAY) },onLongClick={ react(CatGesture.NAP) }
        )) {
            scale(if(facingRight) 1f else -1f,1f) { drawCat(pose,frame.value) }
        }
    }
}

private val catPixels=mapOf(
    'o' to Color(0xff402b30),'d' to Color(0xffaa5433),'a' to Color(0xffdb7d3c),
    'h' to Color(0xffffb552),'c' to Color(0xffffddb1),'p' to Color(0xffe57a88),
    'e' to Color(0xff344d48),'g' to Color(0xffb3db77),
)

private val catBody=listOf(
    "....oooooooo...",
    "..oodaaahhhdo..",
    ".oddaahaahhado.",
    "odaaahaaahhhaao",
    "oddaaaaahhadaco",
    ".oddaaaaacccco.",
    "..ooddddcccoo..",
    "....ooooooo....",
)

private val catHead=listOf(
    "oo.......oo.",
    "odo.....odo.",
    "ohdoo.oohho.",
    "oahhdoahhho.",
    "ohaaahhahhao",
    "ohdohaaohhao",
    "oaagahagahao",
    "ohhaacaahhho",
    ".occpopccco.",
    "..occcccco..",
    "...oooooo...",
)

private fun DrawScope.drawCat(pose:CatPose,frame:Float) {
    val unit=minOf(size.width,size.height)/32f
    val phase=(frame*8).toInt()
    val moving=pose==CatPose.WALK || pose==CatPose.RUN
    val sleeping=pose==CatPose.SLEEP
    val bob=if(moving && phase%2==0 || pose==CatPose.PURR && phase%3==0) 1 else 0
    fun rect(x:Int,y:Int,width:Int,height:Int,color:Color) {
        drawRect(color,Offset(x*unit,y*unit),Size(width*unit,height*unit))
    }
    fun pixels(rows:List<String>,x:Int,y:Int) {
        rows.forEachIndexed { row,line ->
            line.forEachIndexed { column,ink ->
                catPixels[ink]?.let { rect(x+column,y+row,1,1,it) }
            }
        }
    }
    val outline=catPixels.getValue('o')
    val golden=catPixels.getValue('a')
    rect(5,25,22,1,Color.Black.copy(alpha=.22f))
    val tailTip=if(sleeping) 20 else 11+phase%3
    rect(3,tailTip,3,7,outline)
    rect(4,tailTip,1,7,golden)
    rect(4,17,7,3,outline)
    rect(5,18,6,1,golden)
    val frontPaw=if(pose==CatPose.STRETCH) 23 else 19
    for((index,x) in listOf(8,12,frontPaw,frontPaw+3).withIndex()) {
        val offset=if(moving && (phase+index)%2==0) 2 else 0
        val height=if(sleeping) 2 else 5
        rect(x+offset,20+bob,3,height,outline)
        rect(x+offset+1,21+bob,2,height-1,catPixels.getValue('c'))
    }
    pixels(catBody,6,13+if(sleeping) 2 else bob)
    val headX=if(pose==CatPose.STRETCH) 17 else 15
    val headY=if(sleeping) 14 else 7+bob
    pixels(catHead,headX,headY)
    if(sleeping || pose==CatPose.PURR || pose==CatPose.WATCH && phase==7) {
        for(x in listOf(headX+3,headX+7)) rect(x,headY+6,2,1,outline)
    }
    if(pose==CatPose.PURR) {
        val y=2+phase/3
        val pink=catPixels.getValue('p')
        rect(24,y,2,2,pink)
        rect(27,y,2,2,pink)
        rect(24,y+2,5,1,pink)
        rect(25,y+3,3,1,pink)
        rect(26,y+4,1,1,pink)
    } else if(sleeping) {
        val y=3+phase/3
        val cream=catPixels.getValue('c')
        rect(24,y,5,1,cream)
        rect(27,y+1,1,1,cream)
        rect(26,y+2,1,1,cream)
        rect(25,y+3,1,1,cream)
        rect(24,y+4,5,1,cream)
    }
}
