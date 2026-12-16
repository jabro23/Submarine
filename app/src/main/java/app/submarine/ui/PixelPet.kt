package app.submarine.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.systemBarsIgnoringVisibility
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import app.submarine.R
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

internal enum class PixelPet(val show:Int,val hide:Int,val touch:Int,val sleep:Int) {
    CAT(R.string.pixel_cat_show,R.string.pixel_cat_hide,R.string.pixel_cat_touch,R.string.pixel_cat_sleep),
    OCTOPUS(R.string.pixel_octopus_show,R.string.pixel_octopus_hide,R.string.pixel_octopus_touch,R.string.pixel_octopus_sleep),
}

internal data class PixelPetMacro(val active:PixelPet?,val toggle:(PixelPet)->Unit)
internal val LocalPixelPetMacro=staticCompositionLocalOf<PixelPetMacro?> { null }

internal enum class PetPose {
    WATCH, WALK, RUN, DASH, STRETCH, SLEEP, PURR, WAKE,
    SNEAK, POUNCE, GROOM, SCRATCH, ROLL, LAZE,
    TWIRL, BUBBLES, HOVER, COIL, WAVE, CAMOUFLAGE, INK,
}
private enum class PetGesture { PET, PLAY, NAP, WAKE, CHASE, FETCH, HOLD }
private enum class PetTouchRegion { HEAD, BODY, TIP }
private data class PetAction(val gesture:PetGesture,val target:Offset?=null,val landing:Offset?=null,
    val region:PetTouchRegion=PetTouchRegion.BODY)
internal data class PixelPetTouch(val point:Offset,val swipeStart:Offset?=null)

internal fun Modifier.observePixelPetTaps(taps:MutableSharedFlow<PixelPetTouch>):Modifier=composed {
    var origin by remember { mutableStateOf(Offset.Zero) }
    onGloballyPositioned { origin=it.positionInRoot() }.pointerInput(taps) {
        awaitEachGesture {
            val down=awaitFirstDown(requireUnconsumed=false,pass=PointerEventPass.Initial)
            var oneFinger=true
            var moved=false
            while(true) {
                val event=awaitPointerEvent(PointerEventPass.Initial)
                val change=event.changes.firstOrNull { it.id==down.id } ?: break
                val delta=change.position-down.position
                if(event.changes.any { it.id!=down.id }) oneFinger=false
                if(delta.getDistance()>viewConfiguration.touchSlop) moved=true
                if(!change.pressed) {
                    val duration=change.uptimeMillis-down.uptimeMillis
                    if(oneFinger && !moved && duration<viewConfiguration.longPressTimeoutMillis) {
                        taps.tryEmit(PixelPetTouch(origin+change.position))
                    } else if(oneFinger && duration<650 && delta.getDistance()>viewConfiguration.touchSlop*3) {
                        taps.tryEmit(PixelPetTouch(origin+change.position,origin+down.position))
                    }
                    break
                }
            }
        }
    }
}

@Composable internal fun rememberPixelPetTaps()=remember {
    MutableSharedFlow<PixelPetTouch>(extraBufferCapacity=1,onBufferOverflow=BufferOverflow.DROP_OLDEST)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun PixelPetOverlay(pet:PixelPet,modifier:Modifier=Modifier,taps:MutableSharedFlow<PixelPetTouch>?=null) {
    val position=remember { Animatable(Offset(.17f,.68f),Offset.VectorConverter) }
    val ball=remember { Animatable(Offset.Zero,Offset.VectorConverter) }
    val lift=remember { Animatable(0f) }
    var ballVisible by remember { mutableStateOf(false) }
    var pose by remember { mutableStateOf(PetPose.WATCH) }
    var facingRight by remember { mutableStateOf(true) }
    var action by remember { mutableStateOf<PetAction?>(null) }
    var actionId by remember { mutableIntStateOf(0) }
    var playCount by remember { mutableIntStateOf(0) }
    var pressed by remember { mutableStateOf<Offset?>(null) }
    var region by remember { mutableStateOf(PetTouchRegion.BODY) }
    fun perform(next:PetAction) {
        action=next
        actionId++
    }
    val haptics=LocalHapticFeedback.current
    val interaction=remember { MutableInteractionSource() }
    val frame=rememberInfiniteTransition(label="Pixel pet").animateFloat(
        0f,1f,infiniteRepeatable(tween(1000,easing=LinearEasing),RepeatMode.Restart),label="Pixel pet cycle"
    )
    fun react(gesture:PetGesture) {
        val next=if(pose==PetPose.SLEEP && gesture!=PetGesture.NAP) PetGesture.WAKE else gesture
        if(next==PetGesture.PLAY) playCount++
        perform(PetAction(next,region=region))
        haptics.performHapticFeedback(if(next==PetGesture.NAP) HapticFeedbackType.LongPress else HapticFeedbackType.TextHandleMove)
    }

    LaunchedEffect(actionId) {
        ballVisible=false
        lift.snapTo(0f)
        suspend fun hold(next:PetPose,millis:Long) {
            pose=next
            delay(millis)
        }
        suspend fun move(target:Offset,next:PetPose,speed:Int) {
            val delta=target-position.value
            if(abs(delta.x)>.015f) facingRight=delta.x>0f
            pose=next
            val duration=(delta.getDistance()*speed).roundToInt().coerceIn(180,4200)
            position.animateTo(target,tween(duration,easing=if(next==PetPose.WALK) LinearEasing else FastOutSlowInEasing))
        }
        fun roam()=Offset(Random.nextFloat()*.84f+.08f,Random.nextFloat()*.76f+.12f)
        suspend fun pounce(target:Offset) {
            move(position.value+(target-position.value)*.68f,PetPose.SNEAK,3200)
            delay(180)
            move(target,PetPose.POUNCE,880)
            hold(PetPose.WATCH,800)
        }
        suspend fun kickBall(target:Offset,duration:Int) = coroutineScope {
            launch {
                lift.animateTo(0f,keyframes {
                    durationMillis=duration
                    0f at 0
                    .85f at duration/4
                    0f at duration/2
                    .28f at 3*duration/4
                })
            }
            ball.animateTo(target,tween(duration,easing=FastOutSlowInEasing))
        }
        suspend fun fetch(from:Offset,landing:Offset) {
            ball.snapTo(from)
            ballVisible=true
            coroutineScope {
                launch { kickBall(landing,560) }
                delay(90)
                move(landing,PetPose.RUN,1450)
            }
            hold(PetPose.SNEAK,270)
            val direction=if(facingRight) 1f else -1f
            val nudge=(landing+Offset(direction*.14f,-.09f)).withinPetArea()
            coroutineScope {
                launch { kickBall(nudge,360) }
                move(nudge,PetPose.POUNCE,950)
            }
            hold(PetPose.PURR,950)
            ballVisible=false
        }
        var trick=0
        suspend fun playSpecial() {
            if(pet==PixelPet.CAT) {
                when(trick%4) {
                    0 -> pounce(roam())
                    1 -> hold(PetPose.ROLL,3400)
                    2 -> {
                        val target=roam()
                        move(position.value+(target-position.value)*.55f,PetPose.DASH,900)
                        move(target,PetPose.DASH,900)
                        hold(PetPose.WATCH,800)
                    }
                    3 -> hold(PetPose.SCRATCH,2300)
                }
            } else {
                when(trick%4) {
                    0 -> hold(PetPose.TWIRL,2300)
                    1 -> {
                        hold(PetPose.INK,650)
                        move(roam(),PetPose.DASH,1300)
                        hold(PetPose.BUBBLES,1200)
                    }
                    2 -> hold(PetPose.CAMOUFLAGE,4400)
                    3 -> hold(PetPose.WAVE,2400)
                }
            }
        }
        val current=action
        when(current?.gesture) {
            PetGesture.PET -> if(pet==PixelPet.CAT) {
                when(current.region) {
                    PetTouchRegion.HEAD -> { hold(PetPose.PURR,1600); hold(PetPose.GROOM,1200) }
                    PetTouchRegion.BODY -> { hold(PetPose.ROLL,1700); hold(PetPose.PURR,1200) }
                    PetTouchRegion.TIP -> { hold(PetPose.WAKE,420); hold(PetPose.SCRATCH,1100) }
                }
            } else {
                when(current.region) {
                    PetTouchRegion.HEAD -> { hold(PetPose.COIL,620); hold(PetPose.BUBBLES,1500) }
                    PetTouchRegion.BODY -> { hold(PetPose.CAMOUFLAGE,1900); hold(PetPose.PURR,900) }
                    PetTouchRegion.TIP -> { hold(PetPose.WAVE,1700); hold(PetPose.HOVER,900) }
                }
            }
            PetGesture.HOLD -> hold(PetPose.WATCH,1250)
            PetGesture.PLAY -> { trick=playCount-1; playSpecial(); trick++ }
            PetGesture.CHASE -> {
                val target=checkNotNull(current.target)
                val distance=(target-position.value).getDistance()
                val near=distance<.24f
                move(target,if(near) PetPose.WALK else PetPose.DASH,if(near) 2400 else 1450)
                hold(if(near) PetPose.WAVE else PetPose.BUBBLES,1600)
            }
            PetGesture.FETCH -> fetch(checkNotNull(current.target),checkNotNull(current.landing))
            PetGesture.WAKE -> {
                hold(PetPose.WAKE,650)
                hold(PetPose.STRETCH,1100)
            }
            PetGesture.NAP -> {
                pose=PetPose.SLEEP
                awaitCancellation()
            }
            null -> hold(PetPose.WATCH,1100)
        }

        suspend fun nap() {
            if(pet==PixelPet.CAT) hold(PetPose.WATCH,Random.nextLong(8500,15_000))
            hold(PetPose.STRETCH,1300)
            hold(PetPose.SLEEP,if(pet==PixelPet.CAT) Random.nextLong(60_000,115_000) else 30_000)
            hold(PetPose.WAKE,700)
        }
        move(roam(),PetPose.WALK,5200)
        hold(if(pet==PixelPet.CAT) PetPose.GROOM else PetPose.BUBBLES,3200)
        if(current==null) nap()
        val downtime=if(pet==PixelPet.CAT) listOf(PetPose.GROOM,PetPose.LAZE,PetPose.WATCH)
            else listOf(PetPose.COIL,PetPose.HOVER,PetPose.BUBBLES)
        while(true) {
            for(rest in downtime.shuffled()) {
                playSpecial()
                trick++
                hold(rest,Random.nextLong(2200,4300))
                move(roam(),PetPose.WALK,5200)
            }
            nap()
        }
    }

    var origin by remember { mutableStateOf<Offset?>(null) }
    BoxWithConstraints(modifier.windowInsetsPadding(WindowInsets.systemBarsIgnoringVisibility.union(WindowInsets.displayCutout)).padding(horizontal=6.dp,vertical=8.dp)
        .onGloballyPositioned { origin=it.positionInRoot() }) {
        val petSize=minOf(68.dp,maxWidth,maxHeight)
        val travelX=(maxWidth-petSize).coerceAtLeast(0.dp)
        val travelY=(maxHeight-petSize).coerceAtLeast(0.dp)
        val density=LocalDensity.current
        val sprite=with(density) { petSize.toPx() }
        val range=with(density) { Offset(travelX.toPx(),travelY.toPx()) }
        LaunchedEffect(taps,sprite,range) {
            taps?.collect { touch ->
                val areaOrigin=origin ?: return@collect
                val local=touch.point-areaOrigin
                val petOrigin=areaOrigin+Offset(range.x*position.value.x,range.y*position.value.y)
                val relative=(touch.swipeStart ?: touch.point)-petOrigin
                if(pressed!=null || relative.x in 0f..sprite && relative.y in 0f..sprite) return@collect
                val swipe=touch.swipeStart?.let { touch.point-it }
                if(local.x !in 0f..(range.x+sprite) || local.y !in 0f..(range.y+sprite)) return@collect
                if(swipe!=null && (pet!=PixelPet.CAT || abs(swipe.y)>abs(swipe.x) && Random.nextInt(3)!=0)) return@collect
                val target=Offset((local.x-sprite*.5f)/range.x.coerceAtLeast(1f),
                    (local.y-sprite*.5f)/range.y.coerceAtLeast(1f)).withinPetArea()
                when {
                    pose==PetPose.SLEEP -> perform(PetAction(PetGesture.WAKE))
                    pet==PixelPet.CAT -> {
                        val throwDirection=if(swipe!=null) swipe/swipe.getDistance() else {
                            val away=target-position.value
                            if(away.getDistance()<.04f) Offset(.7f,-.7f) else away/away.getDistance()
                        }
                        val landing=(target+throwDirection*(if(swipe!=null) .34f else .20f)).withinPetArea()
                        perform(PetAction(PetGesture.FETCH,target,landing))
                    }
                    else -> perform(PetAction(PetGesture.CHASE,target))
                }
            }
        }
        if(ballVisible) {
            val ballSize=petSize*.34f
            val diameter=with(density) { ballSize.toPx() }
            val label=stringResource(R.string.pixel_pet_ball)
            Canvas(Modifier.offset {
                val point=ball.value
                val x=(range.x*point.x+sprite*.5f-diameter*.5f).roundToInt()
                val y=(range.y*point.y+sprite*.72f-diameter*.5f).roundToInt()
                IntOffset(x,y)
            }.size(ballSize).semantics { contentDescription=label }) {
                drawPetBall(lift.value,frame.value)
            }
        }
        val petLabel=stringResource(pet.touch)
        val sleepLabel=stringResource(pet.sleep)
        val sleeping=pose==PetPose.SLEEP
        val tapLabel=if(sleeping) stringResource(R.string.pixel_pet_wake) else petLabel
        val sleepState=if(sleeping) stringResource(R.string.pixel_pet_sleeping) else null
        Canvas(Modifier.offset {
            IntOffset((travelX*position.value.x).roundToPx(),(travelY*position.value.y).roundToPx())
        }.size(petSize).pointerInput(pet) {
            awaitEachGesture {
                val down=awaitFirstDown(requireUnconsumed=false,pass=PointerEventPass.Initial)
                fun feedback(point:Offset) {
                    val local=Offset((point.x/size.width.coerceAtLeast(1)).coerceIn(0f,1f),
                        (point.y/size.height.coerceAtLeast(1)).coerceIn(0f,1f))
                    val x=if(facingRight) local.x else 1f-local.x
                    pressed=local
                    region=when(pet) {
                        PixelPet.CAT -> when {
                            x>.45f && local.y<.56f -> PetTouchRegion.HEAD
                            x<.24f -> PetTouchRegion.TIP
                            else -> PetTouchRegion.BODY
                        }
                        PixelPet.OCTOPUS -> when {
                            local.y<.44f -> PetTouchRegion.HEAD
                            local.y>.58f -> PetTouchRegion.TIP
                            else -> PetTouchRegion.BODY
                        }
                    }
                }
                feedback(down.position)
                if(pose!=PetPose.SLEEP) {
                    perform(PetAction(PetGesture.HOLD))
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                }
                var stroked=false
                var lastFeedback=down.uptimeMillis
                var lastPoint=down.position
                try {
                    while(true) {
                        val event=awaitPointerEvent(PointerEventPass.Initial)
                        val change=event.changes.firstOrNull { it.id==down.id } ?: break
                        if(event.changes.any { it.id!=down.id }) break
                        if(!change.pressed) {
                            if(stroked) react(PetGesture.PET)
                            break
                        }
                        feedback(change.position)
                        if((change.position-lastPoint).getDistance()>viewConfiguration.touchSlop &&
                            change.uptimeMillis-lastFeedback>=140) {
                            stroked=true
                            lastFeedback=change.uptimeMillis
                            lastPoint=change.position
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        }
                    }
                } finally { pressed=null }
            }
        }.semantics {
            contentDescription=petLabel
            if(sleepState!=null) stateDescription=sleepState
        }.combinedClickable(
            interactionSource=interaction,indication=null,role=Role.Button,
            onClickLabel=tapLabel,onLongClickLabel=sleepLabel,onClick={ react(PetGesture.PET) },
            onDoubleClick={ react(PetGesture.PLAY) },onLongClick={ react(PetGesture.NAP) }
        )) {
            val progress=frame.value
            val contact=pressed
            val drawnPose=if(contact==null || pose==PetPose.SLEEP) pose else when(pet) {
                PixelPet.CAT -> when(region) {
                    PetTouchRegion.HEAD -> PetPose.PURR
                    PetTouchRegion.BODY -> PetPose.STRETCH
                    PetTouchRegion.TIP -> PetPose.WAKE
                }
                PixelPet.OCTOPUS -> when(region) {
                    PetTouchRegion.HEAD -> PetPose.COIL
                    PetTouchRegion.BODY -> PetPose.CAMOUFLAGE
                    PetTouchRegion.TIP -> PetPose.WAVE
                }
            }
            val turn=when(drawnPose) {
                PetPose.TWIRL -> 360f*progress
                PetPose.ROLL -> 62f*sin(progress*3.141593f)
                else -> contact?.let { (it.x-.5f)*14f } ?: 0f
            }
            val squash=if(contact!=null && pose!=PetPose.SLEEP) .89f else 1f
            rotate(turn) {
                scale(if(facingRight) 1f else -1f,squash,pivot=Offset(center.x,size.height*.78f)) {
                    when(pet) {
                        PixelPet.CAT -> drawCat(drawnPose,progress)
                        PixelPet.OCTOPUS -> drawOctopus(drawnPose,progress)
                    }
                }
            }
        }
    }
}

private fun Offset.withinPetArea()=Offset(x.coerceIn(0f,1f),y.coerceIn(0f,1f))

private fun DrawScope.drawPetBall(lift:Float,frame:Float) {
    val unit=size.width/12f
    fun pixels(x:Int,y:Int,w:Int,h:Int,color:Color) {
        drawRect(color,Offset(x*unit,y*unit),Size(w*unit,h*unit))
    }
    pixels(3,10,6,1,Color.Black.copy(alpha=.30f-lift*.17f))
    val height=2-(lift*10).roundToInt()
    val rim=Color(0xff6a343c)
    val fill=Color(0xfff28682)
    pixels(4,height,4,8,rim)
    pixels(2,height+2,8,4,rim)
    pixels(3,height+1,6,6,rim)
    pixels(4,height+1,4,6,fill)
    pixels(3,height+2,6,4,fill)
    pixels(4+(frame*4).toInt()%3,height+2,2,3,Color(0xffffd6a5))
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

private fun DrawScope.drawCat(pose:PetPose,frame:Float) {
    val unit=minOf(size.width,size.height)/32f
    val phase=(frame*if(pose==PetPose.DASH) 16 else 8).toInt()
    val moving=pose==PetPose.WALK || pose==PetPose.RUN || pose==PetPose.SNEAK || pose==PetPose.POUNCE || pose==PetPose.DASH
    val sleeping=pose==PetPose.SLEEP
    val bob=if(moving && phase%2==0 || pose==PetPose.PURR && phase%3==0) 1 else 0
    val lift=when(pose) {
        PetPose.POUNCE -> (5f*sin(frame*3.141593f)).roundToInt()
        PetPose.WAKE -> 2
        else -> 0
    }
    fun rect(x:Int,y:Int,width:Int,height:Int,color:Color) {
        drawRect(color,Offset(x*unit,(y-lift)*unit),Size(width*unit,height*unit))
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
    val crouching=sleeping || pose==PetPose.SNEAK || pose==PetPose.LAZE
    val sitting=pose==PetPose.WATCH
    val bodyY=13+if(crouching || sitting) 2 else bob
    for((index,hip) in listOf(8,11,15,17).withIndex()) {
        val foot=hip+when {
            pose==PetPose.STRETCH && index>=2 -> 4
            pose==PetPose.SCRATCH && index>=2 -> 3+(phase+index)%2
            moving && (phase+index)%2==0 -> 2
            moving -> -1
            else -> 0
        }
        val endY=if(sleeping) 25 else 24+bob
        val jointY=bodyY+4
        // Keep the hip inside the body even when the paw swings out.
        for(y in jointY..endY) {
            val x=hip+((foot-hip)*(y-jointY).toFloat()/(endY-jointY)).roundToInt()
            rect(x,y,3,1,outline)
            if(y>jointY && y<endY) rect(x+1,y,1,1,catPixels.getValue('c'))
        }
    }
    pixels(catBody,if(sitting) 8 else 6,bodyY)
    val headX=if(pose==PetPose.STRETCH) 17 else 15
    val headY=when {
        sleeping -> 14
        crouching -> 10
        sitting -> 7+if(phase==0) 1 else 0
        else -> 7+bob
    }
    pixels(catHead,headX,headY)
    if(sleeping || pose==PetPose.PURR || (pose==PetPose.WATCH || pose==PetPose.LAZE) && phase>=6) {
        for(x in listOf(headX+3,headX+7)) rect(x,headY+6,2,1,outline)
    }
    if(pose==PetPose.GROOM && phase<5) {
        rect(18,headY+8,4,3,outline)
        rect(19,headY+8,2,2,catPixels.getValue('c'))
    }
    if(pose==PetPose.SCRATCH && phase%2==0) {
        for(index in 0..2) {
            rect(24+index*2,22-index%2,1,2,catPixels.getValue('c'))
        }
    }
    if(pose==PetPose.DASH) {
        for(index in 0..2) rect(phase%3+index*2,22+index,2,1,golden.copy(alpha=.52f-index*.12f))
    }
    if(pose==PetPose.ROLL) {
        rect(9,headY+1,2,2,catPixels.getValue('c'))
        rect(27,headY+1,2,2,catPixels.getValue('c'))
    }
    if(pose==PetPose.WAKE) {
        rect(26,3,1,3,golden)
        rect(26,7,1,1,golden)
    }
    if(pose==PetPose.PURR) {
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

private val octopusPixels=mapOf(
    'o' to Color(0xff3d285b),'d' to Color(0xff824fb2),'a' to Color(0xffaf75da),
    'h' to Color(0xffdc9deb),'p' to Color(0xffff9dad),'c' to Color(0xfffbcafa),
    'e' to Color(0xff30243f),'g' to Color(0xfff2dfff),
)

private val octopusHead=listOf(
    ".....oooooo.....",
    "...oodhhhhaoo...",
    "..odahhhhhhaao..",
    ".odahhhahhhaaao.",
    ".odaaahaaaaado.",
    "odaaahaaaaaaado",
    "odaeaaaaaaeado",
    "odagaaaaaagado",
    "odpaaccaaapado",
    ".odaaaaaaaaado.",
    "..oodaaaaadoo..",
    "....oooooooo....",
)

private val octopusArmTips=listOf(3 to 17,5 to 23,9 to 26,13 to 27,18 to 27,22 to 26,26 to 23,28 to 17)

internal fun DrawScope.drawOctopus(pose:PetPose,frame:Float) {
    val unit=minOf(size.width,size.height)/32f
    val phase=(frame*8).toInt()
    val bob=when(pose) {
        PetPose.RUN,PetPose.DASH,PetPose.TWIRL -> -(phase%3)
        PetPose.HOVER -> (3f*sin(frame*6.283185f)).roundToInt()
        PetPose.COIL -> 3
        PetPose.WAKE -> -2
        PetPose.WALK,PetPose.PURR -> phase%2
        PetPose.SLEEP -> 3
        else -> 0
    }
    fun rect(x:Int,y:Int,width:Int,height:Int,color:Color) {
        drawRect(color,Offset(x*unit,y*unit),Size(width*unit,height*unit))
    }
    val outline=octopusPixels.getValue('o')
    val camoTint=if(phase<4) Color(0xff47cfb6) else Color(0xffeb91b2)
    fun paint(ink:Char):Color {
        val color=octopusPixels.getValue(ink)
        return if(pose==PetPose.CAMOUFLAGE && ink in "dha")
            lerp(color,camoTint,.65f*sin((phase%4)*.785398f)) else color
    }
    val violet=paint('a')
    val pink=octopusPixels.getValue('p')
    rect(5,29,22,1,Color.Black.copy(alpha=.18f))
    if(pose==PetPose.INK) {
        val ink=outline.copy(alpha=.8f-phase*.075f)
        val shift=phase/2
        rect(3-shift,15+shift,7,5,ink)
        rect(2,18+shift,11,4,ink)
        rect(5,22+shift,7,3,ink)
        rect(14,22+shift,2,2,ink)
    }
    val headY=7+bob
    for((index,tip) in octopusArmTips.withIndex()) {
        val shoulder=9+index*2
        val spread=when(pose) {
            PetPose.STRETCH,PetPose.TWIRL -> if(index<4) -1 else 1
            PetPose.SLEEP,PetPose.COIL -> if(index<4) 2 else -2
            PetPose.DASH -> if(index<4) -1 else -3
            else -> 0
        }
        val wave=when(pose) {
            PetPose.WAVE -> if(index>=6) -3-phase%4 else 0
            PetPose.COIL -> -3+index%2
            PetPose.HOVER -> (phase+index)%2
            PetPose.SLEEP -> 1
            PetPose.WALK,PetPose.RUN,PetPose.DASH,PetPose.PURR,PetPose.TWIRL -> (phase+index)%3-1
            else -> 0
        }
        val tipX=tip.first+spread
        val tipY=tip.second+wave
        val curve=if(index<4) -1 else 1
        fun arm(x1:Int,y1:Int,x2:Int,y2:Int,stroke:Boolean) {
            val steps=maxOf(kotlin.math.abs(x2-x1),kotlin.math.abs(y2-y1),1)
            for(step in 0..steps) {
                val x=x1+((x2-x1)*step.toFloat()/steps).roundToInt()
                val y=y1+((y2-y1)*step.toFloat()/steps).roundToInt()
                if(stroke) rect(x-1,y-1,3,3,outline) else rect(x,y,1,1,violet)
            }
        }
        val elbowX=(shoulder+tipX)/2+curve
        val elbowY=maxOf(headY+9,tipY-2)
        for(stroke in listOf(true,false)) {
            arm(shoulder,headY+8,elbowX,elbowY,stroke)
            arm(elbowX,elbowY,tipX,tipY,stroke)
        }
        rect(tipX,tipY,1,1,pink)
    }
    octopusHead.forEachIndexed { y,row -> row.forEachIndexed { x,ink ->
        if(ink in octopusPixels) rect(x+8,y+headY,1,1,paint(ink))
    } }
    when(pose) {
        PetPose.BUBBLES,PetPose.PURR,PetPose.TWIRL,PetPose.RUN,PetPose.DASH,PetPose.SLEEP -> {
            for(index in 0..2) {
                val y=12-(phase+index*3)%8
                val x=23+index*2
                val bubble=Color(0xffa1e6ff).copy(alpha=.85f-y*.035f)
                rect(x,y,2,1,bubble)
                rect(x-1,y+1,1,2,bubble)
                rect(x+2,y+1,1,2,bubble)
                rect(x,y+3,2,1,bubble)
            }
        }
        else -> Unit
    }
    if(pose==PetPose.SLEEP || pose==PetPose.COIL || pose==PetPose.PURR || pose==PetPose.WATCH && phase==7) {
        for(x in listOf(11,18)) {
            rect(x,headY+6,3,2,violet)
            rect(x,headY+7,2,1,outline)
        }
    }
}
