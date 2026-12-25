package app.submarine.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.submarine.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.*
import kotlin.random.Random

private enum class Dance(val label:Int) {
    STEPS(R.string.dancer_steps), HOPS(R.string.dancer_hops),
    TWIRL(R.string.dancer_twirl), GROOVE(R.string.dancer_groove)
}

internal enum class Gesture {
    WAVE, BOW, SPIN, HOP, FOLLOW, DRAG, SHY, KISS, DREAM, WALK, RUN, INSPECT, TOUCH,
    WIPE, COUGH, STRETCH, PEEK, FIREFLY, STARS, BUBBLES, JUGGLE, HIDE, TIPTOE, RIBBON, FLOWER,
    CHEER, YOYO, CATCH, STUMBLE, BALANCE, CURTSY, LOOK_AROUND, SEATED, CLAP, STAR_CATCH, SKIP, GOODBYE
}

@Composable private fun dancerSheet(pet:PixelPet):ImageBitmap =
    ImageBitmap.imageResource(if(pet.dancer<3) R.drawable.dance_friends else R.drawable.dance_school)

private fun DrawScope.drawDancer(sheet:ImageBitmap,pet:PixelPet,pose:Int) {
    val cell=IntSize(sheet.width/3,sheet.height/4)
    val pixels=size.minDimension.roundToInt()
    drawImage(sheet,srcOffset=IntOffset(pet.dancer%3*cell.width,pose*cell.height),srcSize=cell,
        dstSize=IntSize(pixels,pixels),filterQuality=FilterQuality.Low)
}

private fun DrawScope.selectionLight(color:Color,alpha:Float) {
    if(alpha<=0f) return
    drawCircle(Brush.radialGradient(0f to color.copy(alpha=alpha*.52f),
        .55f to color.copy(alpha=alpha*.28f),1f to Color.Transparent))
}

@Composable internal fun DancerIcon(pet:PixelPet,selected:Boolean,modifier:Modifier=Modifier.size(32.dp)) {
    val sheet=dancerSheet(pet)
    val color=MaterialTheme.colorScheme.primary
    Canvas(modifier) {
        if(selected) selectionLight(color,1f)
        drawDancer(sheet,pet,0)
    }
}

private val removeHalo=ColorFilter.colorMatrix(ColorMatrix(floatArrayOf(
    1f,0f,0f,0f,0f, 0f,1f,0f,0f,0f, 0f,0f,1f,0f,0f, 0f,0f,0f,5f,-990f
)))

private fun DrawScope.drawMotion(atlas:ImageBitmap,pet:PixelPet,frame:Int,dance:Boolean) {
    val cell=IntSize(atlas.width/4,atlas.height/6)
    val pixels=size.minDimension.roundToInt()
    val row=pet.dancer%3*2+frame/4
    drawImage(atlas,srcOffset=IntOffset(frame%4*cell.width,row*cell.height),srcSize=cell,
        dstSize=IntSize(pixels,pixels),filterQuality=FilterQuality.Low,colorFilter=if(dance) removeHalo else null)
}

/** The animation clock stays continuous as the tempo estimate is updated or the track is quiet. */
internal class DanceClock {
    private var previous=-1
    private var beats=0f
    fun update(timeMs:Int,bpm:Float):Float {
        val elapsed=timeMs-previous
        if(previous<0 || elapsed<0 || elapsed>500) beats=timeMs*bpm/60000f
        else beats+=elapsed*bpm/60000f
        previous=timeMs
        return beats
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun DancingCharacter(pet:PixelPet,modifier:Modifier,taps:kotlinx.coroutines.flow.MutableSharedFlow<PixelPetTouch>?) {
    val sheet=dancerSheet(pet)
    val gestures=ImageBitmap.imageResource(if(pet.dancer<3) R.drawable.dance_gestures_friends else R.drawable.dance_gestures_school)
    val gaitSheet=ImageBitmap.imageResource(if(pet.dancer<3) R.drawable.dance_gait_friends else R.drawable.dance_gait_school)
    val danceSheet=ImageBitmap.imageResource(if(pet.dancer<3) R.drawable.dance_steps_friends else R.drawable.dance_steps_school)
    val seats=ImageBitmap.imageResource(if(pet.dancer<3) R.drawable.dance_seated_friends else R.drawable.dance_seated_school)
    val scene=LocalDancerScene.current
    val interactionSource=remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val glow=animateFloatAsState(if(pressed) 1f else 0f,tween(180),label="Character selection")
    val glowColor=MaterialTheme.colorScheme.primary
    val name=stringResource(pet.touch)
    val wake=stringResource(R.string.pixel_pet_wake)
    val haptics=LocalHapticFeedback.current
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    val track=SharedAudio.spectrumTrack
    val music=SharedAudio.playing && !SharedAudio.isVoiceTrack && track!=null
    var sleeping by remember { mutableStateOf(false) }
    var dance by remember { mutableStateOf(Dance.entries[pet.dancer%Dance.entries.size]) }
    var action by remember { mutableStateOf<Gesture?>(null) }
    var actionId by remember { mutableIntStateOf(0) }
    var pose by remember { mutableIntStateOf(0) }
    var beats by remember { mutableFloatStateOf(0f) }
    var gaitPhase by remember { mutableFloatStateOf(0f) }
    var lastAttention by remember { mutableLongStateOf(0L) }
    var origin by remember { mutableStateOf(Offset.Zero) }
    var destination by remember { mutableStateOf(Offset.Zero) }
    var facingLeft by remember { mutableStateOf(false) }
    var idleGesture by remember { mutableStateOf<Gesture?>(null) }
    var seatedPose by remember { mutableIntStateOf(0) }
    var area by remember { mutableStateOf(Offset.Zero) }
    var sidePx by remember { mutableFloatStateOf(0f) }
    val reactions=remember(pet) {
        when(pet) {
            PixelPet.MIO -> listOf(Gesture.WAVE,Gesture.KISS,Gesture.PEEK,Gesture.HOP)
            PixelPet.RIN -> listOf(Gesture.HOP,Gesture.SPIN,Gesture.KISS,Gesture.STRETCH)
            PixelPet.YUKI -> listOf(Gesture.SPIN,Gesture.DREAM,Gesture.BOW,Gesture.KISS)
            PixelPet.AOI -> listOf(Gesture.SHY,Gesture.KISS,Gesture.PEEK,Gesture.BOW)
            PixelPet.HANA -> listOf(Gesture.HOP,Gesture.WAVE,Gesture.SHY,Gesture.KISS)
            else -> listOf(Gesture.DREAM,Gesture.SPIN,Gesture.KISS,Gesture.SHY)
        }
    }
    val signature=remember(pet) {
        when(pet) {
            PixelPet.MIO -> Gesture.FIREFLY
            PixelPet.RIN -> Gesture.JUGGLE
            PixelPet.YUKI -> Gesture.STARS
            PixelPet.AOI -> Gesture.HIDE
            PixelPet.HANA -> Gesture.FLOWER
            else -> Gesture.RIBBON
        }
    }
    var interaction by remember { mutableIntStateOf(0) }
    var lastScene by remember { mutableStateOf<Gesture?>(null) }
    val position=remember { Animatable(Offset(.5f,.39f),Offset.VectorConverter) }
    val idle=remember { Animatable(0f) }
    val scope=rememberCoroutineScope()
    val dancing=music && !sleeping
    fun perform(gesture:Gesture) {
        scene?.dusty=null
        scene?.stand()
        idleGesture=null
        action=gesture
        actionId++
    }
    LaunchedEffect(track,dancing,lifecycle) {
        if(!dancing || track==null) return@LaunchedEffect
        scene?.stand()
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val clock=DanceClock()
            var bpm=120f
            var segment=-1
            var probe:kotlinx.coroutines.Job?=null
            try {
                while(isActive) {
                    withFrameNanos { }
                    val time=SharedAudio.spectrumPositionMs()
                    if(time/5000!=segment) {
                        segment=time/5000
                        probe?.cancel()
                        probe=launch {
                            val estimate=track.tempoAt(time)
                            if(estimate!=null) bpm=estimate
                        }
                    }
                    beats=clock.update(time,bpm)
                }
            } finally { probe?.cancel() }
        }
    }
    fun positionFor(point:Offset)=Offset(
        ((point.x-origin.x-sidePx/2)/area.x.coerceAtLeast(1f)).coerceIn(0f,1f),
        ((point.y-origin.y-sidePx/2)/area.y.coerceAtLeast(1f)).coerceIn(0f,1f))
    suspend fun move(target:Offset,run:Boolean) {
        facingLeft=target.x<position.value.x
        idleGesture=if(run) Gesture.RUN else Gesture.WALK
        val start=position.value
        val delta=target-start
        val pixels=Offset(delta.x*area.x,delta.y*area.y).getDistance()
        val stride=sidePx.coerceAtLeast(1f)*(if(run) .94f else .62f)
        val cycles=(pixels/stride).coerceAtLeast(.75f)
        val duration=(cycles*(if(run) 340 else 580)).roundToInt().coerceIn(200,4600)
        gaitPhase=0f
        position.animateTo(target,tween(duration,easing=LinearEasing)) {
            gaitPhase=(value-start).getDistance()/delta.getDistance().coerceAtLeast(.0001f)*cycles
        }
        idleGesture=null
    }
    suspend fun play(gesture:Gesture,duration:Int) {
        idleGesture=gesture
        pose=when(gesture) {
            Gesture.BOW,Gesture.DREAM,Gesture.STARS -> 3
            Gesture.WAVE,Gesture.PEEK,Gesture.FIREFLY,Gesture.FLOWER -> 2
            Gesture.HOP,Gesture.SPIN,Gesture.STRETCH,Gesture.JUGGLE,Gesture.CHEER -> 1
            else -> 0
        }
        idle.snapTo(0f)
        idle.animateTo(1f,tween(duration))
        idleGesture=null
    }
    fun seatPosition(bounds:androidx.compose.ui.geometry.Rect):Offset {
        val x=(bounds.center.x-origin.x-sidePx/2f)/area.x.coerceAtLeast(1f)
        // The hands rest on the edge at slightly different heights on the two sprite sheets.
        val seatHeight=if(pet.dancer<3) .70f else .68f
        val y=(bounds.top-origin.y-sidePx*seatHeight)/area.y.coerceAtLeast(1f)
        return Offset(x,y)
    }
    suspend fun sitOnMessage() {
        val board=scene ?: return
        val target=board.bubbles.entries.filter { (_,rect) ->
            rect.width>sidePx*.8f && rect.height>sidePx*.32f &&
                rect.top>origin.y+sidePx*1.35f && rect.top<origin.y+area.y-sidePx*.15f
        }.randomOrNull() ?: return
        val id=target.key
        val start=target.value
        val end=seatPosition(start)
        if(end.x !in 0f..1f || end.y !in 0f..1f) return
        move(end,false)
        if(board.bubbles[id]!=start) return
        board.sit(id)
        idleGesture=Gesture.SEATED
        seatedPose=0
        try {
            val random=Random.Default
            repeat(random.nextInt(2,6)) {
                if(board.seatId!=id) return
                seatedPose=0
                delay(random.nextLong(1000,6500))
                if(board.seatId!=id) return
                when(random.nextInt(4)) {
                    0 -> { seatedPose=3; delay(random.nextLong(600,2800)) }
                    1 -> { seatedPose=random.nextInt(1,3); delay(random.nextLong(950,3000)) }
                    else -> {
                        val interval=random.nextLong(240,450)
                        repeat(random.nextInt(2,7)) { step ->
                            if(board.seatId!=id) return
                            seatedPose=if(step%2==0) 1 else 2
                            delay(interval)
                            seatedPose=0
                            delay(interval/2)
                        }
                    }
                }
            }
        } finally {
            if(board.seatId==id) board.stand()
            idleGesture=null
        }
        play(Gesture.HOP,380)
    }
    suspend fun act(gesture:Gesture) {
        when(gesture) {
            Gesture.SEATED -> sitOnMessage()
            Gesture.CLAP -> {
                play(Gesture.CLAP,1300)
                play(Gesture.CHEER,950)
            }
            Gesture.STAR_CATCH -> {
                play(Gesture.STARS,1800)
                play(Gesture.STAR_CATCH,1350)
                play(Gesture.SHY,900)
            }
            Gesture.SKIP -> {
                val start=position.value
                val side=if(start.x<.5f) 1f else -1f
                val target=Offset((start.x+side*.12f).coerceIn(0f,1f),start.y)
                play(Gesture.HOP,400)
                move(target,true)
                play(Gesture.SKIP,900)
                play(Gesture.BALANCE,750)
            }
            Gesture.GOODBYE -> {
                play(Gesture.WAVE,840)
                play(Gesture.KISS,1200)
                play(Gesture.CURTSY,900)
            }
            Gesture.FIREFLY -> {
                play(Gesture.INSPECT,650)
                play(Gesture.FIREFLY,2600)
                play(Gesture.TOUCH,420)
                play(Gesture.SHY,880)
            }
            Gesture.STARS -> {
                play(Gesture.DREAM,1200)
                play(Gesture.STARS,3600)
                play(Gesture.WAVE,600)
            }
            Gesture.BUBBLES -> {
                play(Gesture.BUBBLES,3400)
                play(Gesture.TOUCH,390)
                play(Gesture.CHEER,740)
            }
            Gesture.YOYO -> {
                play(Gesture.INSPECT,400)
                play(Gesture.YOYO,4100)
                play(Gesture.CATCH,420)
                play(Gesture.CURTSY,820)
            }
            Gesture.STUMBLE -> {
                play(Gesture.STUMBLE,670)
                play(Gesture.BALANCE,1350)
                play(Gesture.SHY,800)
            }
            Gesture.LOOK_AROUND -> {
                play(Gesture.LOOK_AROUND,2000)
                play(Gesture.PEEK,550)
                play(Gesture.BOW,600)
            }
            Gesture.JUGGLE -> {
                play(Gesture.JUGGLE,2800)
                play(Gesture.BOW,700)
            }
            Gesture.HIDE -> {
                val left=position.value.x<.5f
                val edge=if(left) 0f else 1f
                move(Offset(edge,position.value.y),false)
                facingLeft=!left
                play(Gesture.HIDE,2300)
                delay(700)
                play(Gesture.PEEK,800)
                play(Gesture.WAVE,600)
                move(Offset(if(left) .2f else .8f,position.value.y),false)
            }
            Gesture.TIPTOE -> {
                val start=position.value
                val end=Offset((start.x+if(start.x<.5f) .13f else -.13f).coerceIn(0f,1f),start.y)
                play(Gesture.TIPTOE,900)
                move(end,false)
                play(Gesture.INSPECT,1700)
                move(start,false)
            }
            Gesture.RIBBON -> {
                play(Gesture.RIBBON,2100)
                play(Gesture.SPIN,780)
                play(Gesture.BOW,740)
            }
            Gesture.FLOWER -> {
                play(Gesture.FLOWER,2900)
                play(Gesture.KISS,1200)
            }
            Gesture.CHEER -> {
                play(Gesture.HOP,440)
                play(Gesture.CHEER,1350)
                play(Gesture.WAVE,800)
            }
            else -> play(gesture,when(gesture) {
                Gesture.SPIN -> 740
                Gesture.SHY,Gesture.KISS,Gesture.DREAM -> 1500
                else -> 620
            })
        }
    }
    suspend fun visitMessage() {
        val board=scene ?: return
        val target=board.bubbles.entries.filter { (_,rect) ->
            rect.width>sidePx*.6f && rect.height>sidePx*.5f && rect.top>origin.y+sidePx &&
                rect.bottom<origin.y+area.y && rect.width<area.x*.92f
        }.randomOrNull() ?: return
        val rect=target.value
        val onLeft=rect.left-origin.x>origin.x+area.x+sidePx-rect.right
        val edge=if(onLeft) rect.left else rect.right
        val sign=if(onLeft) -1 else 1
        val center=Offset(edge+sign*sidePx*.42f,rect.center.y)
        val clean=Random.nextInt(3)!=0
        val key=target.key
        try {
            if(clean) {
                board.wipe.snapTo(0f)
                board.dust.snapTo(0f)
                board.dusty=key
                board.dust.animateTo(1f,tween(450))
            }
            move(positionFor(center),false)
            facingLeft=!onLeft
            play(Gesture.INSPECT,Random.nextInt(900,2200))
            if(board.bubbles[key]!=rect || clean && board.dusty!=key) return
            play(Gesture.TOUCH,500)
            if(clean) {
                idleGesture=Gesture.WIPE
                val width=minOf(rect.width*.82f,area.x*.68f)
                val start=positionFor(Offset(rect.left+sidePx*.02f,rect.center.y))
                val end=positionFor(Offset(rect.left+width,rect.center.y))
                position.animateTo(start,tween(400))
                facingLeft=false
                kotlinx.coroutines.coroutineScope {
                    val motion=launch { position.animateTo(end,tween(1600)) }
                    val rub=launch {
                        repeat(4) {
                            idle.snapTo(0f)
                            idle.animateTo(1f,tween(400))
                        }
                    }
                    board.wipe.animateTo(1f,tween(1600))
                    motion.join()
                    rub.join()
                }
                if(board.dusty==key && Random.nextBoolean()) play(Gesture.COUGH,900)
            }
        } finally {
            if(board.dusty==key) board.dusty=null
            idleGesture=null
        }
    }
    LaunchedEffect(actionId,sleeping,dancing,lifecycle,scene) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if(sleeping) {
                pose=3
                while(isActive) {
                    idle.animateTo(1f,tween(1900))
                    idle.animateTo(0f,tween(2100))
                }
            }
            val gesture=action
            if(gesture!=null) {
                when(gesture) {
                    Gesture.FOLLOW -> {
                        move(destination,true)
                        play(Gesture.WAVE,580)
                    }
                    Gesture.DRAG -> return@repeatOnLifecycle
                    else -> act(gesture)
                }
                action=null
            }
            if(dancing) return@repeatOnLifecycle
            val random=Random.Default
            var previous=-1
            while(isActive) {
                pose=0
                idle.snapTo(0f)
                idle.animateTo(1f,tween(1300+pet.dancer*160))
                delay(random.nextLong(350,2400))
                pose=3
                delay(random.nextLong(120,270))
                pose=0
                val pause=when(random.nextInt(6)) {
                    0 -> random.nextLong(350,1100)
                    1,2 -> random.nextLong(1500,4400)
                    3,4 -> random.nextLong(5500,12000)
                    else -> random.nextLong(15000,32000)
                }
                delay(pause)
                val pick=random.nextInt(38)
                val next=if(pick==previous) (pick+7)%38 else pick
                previous=next
                when(next) {
                    0,1 -> move(Offset(random.nextFloat()*.8f+.1f,random.nextFloat()*.6f+.24f),false)
                    2 -> move(Offset(random.nextFloat()*.8f+.1f,random.nextFloat()*.6f+.24f),true)
                    3,4,5 -> visitMessage()
                    6 -> play(Gesture.DREAM,random.nextInt(3500,8500))
                    7 -> play(Gesture.SHY,1600)
                    8 -> play(Gesture.KISS,1600)
                    9 -> play(Gesture.INSPECT,random.nextInt(1800,4100))
                    10,11 -> play(reactions.random(),950)
                    12 -> { play(Gesture.PEEK,750); delay(1000); play(Gesture.SHY,1400) }
                    13 -> { play(Gesture.STRETCH,1100); play(Gesture.DREAM,3400) }
                    14 -> { play(Gesture.HOP,500); play(Gesture.WAVE,800) }
                    15,16,17 -> act(signature)
                    18,19,20,21,22,23 -> {
                        val options=listOf(Gesture.STARS,Gesture.FIREFLY,Gesture.BUBBLES,Gesture.JUGGLE,
                            Gesture.HIDE,Gesture.TIPTOE,Gesture.RIBBON,Gesture.FLOWER,Gesture.CHEER)
                        val next=options.filter { it!=lastScene }.random()
                        lastScene=next
                        act(next)
                    }
                    24,25,26 -> act(Gesture.YOYO)
                    27 -> act(Gesture.STUMBLE)
                    28 -> act(Gesture.LOOK_AROUND)
                    29,30,31,32 -> sitOnMessage()
                    33 -> act(Gesture.CLAP)
                    34 -> act(Gesture.STAR_CATCH)
                    35 -> act(Gesture.SKIP)
                    36 -> act(Gesture.GOODBYE)
                    else -> delay(random.nextLong(4500,12000))
                }
            }
        }
    }

    BoxWithConstraints(modifier.windowInsetsPadding(WindowInsets.systemBarsIgnoringVisibility.union(WindowInsets.displayCutout))
        .padding(horizontal=6.dp,vertical=8.dp).onGloballyPositioned { origin=it.positionInRoot() }) {
        val side=minOf(76.dp,maxWidth,maxHeight)
        val density=LocalDensity.current
        val sizePx=with(density) { side.toPx() }
        val range=with(density) { Offset((maxWidth-side).toPx(),(maxHeight-side).toPx()) }
        SideEffect { area=range; sidePx=sizePx }
        fun bounded(point:Offset)=Offset(point.x.coerceIn(0f,1f),point.y.coerceIn(0f,1f))
        LaunchedEffect(taps,range,sleeping,dancing) {
            if(sleeping || dancing) return@LaunchedEffect
            taps?.collect { touch ->
                val local=(touch.swipeStart ?: touch.point)-origin
                val relative=local-Offset(position.value.x*range.x,position.value.y*range.y)
                if(relative.x in 0f..sizePx && relative.y in 0f..sizePx) return@collect
                if(local.x !in 0f..(range.x+sizePx) || local.y !in 0f..(range.y+sizePx)) return@collect
                if(scene?.seatId!=null) return@collect
                if(scene!=null && scene.dusty!=null) { scene.dusty=null; perform(Gesture.PEEK); return@collect }
                val now=android.os.SystemClock.uptimeMillis()
                if(now-lastAttention<3500 || action!=null || idleGesture==Gesture.RUN || idleGesture==Gesture.WALK) return@collect
                val point=touch.point-origin
                val delta=touch.swipeStart?.let { touch.point-it }
                if(delta!=null) {
                    if(abs(delta.x)<sizePx*1.6f || abs(delta.x)<abs(delta.y)*1.6f) return@collect
                    val distance=if(delta.x>0) .24f else -.24f
                    destination=bounded(position.value+Offset(distance,0f))
                    if(destination!=position.value) perform(Gesture.FOLLOW)
                } else {
                    if(Random.nextInt(3)!=0) return@collect
                    facingLeft=point.x<position.value.x*range.x+sizePx/2
                    perform(if(relative.getDistance()<sizePx*2.5f) reactions.random() else Gesture.INSPECT)
                }
                lastAttention=now
            }
        }
        LaunchedEffect(scene,range) {
            if(scene==null) return@LaunchedEffect
            snapshotFlow { scene.seatBounds }.collect { bounds ->
                if(bounds!=null) {
                    val anchor=seatPosition(bounds)
                    if(anchor.y !in 0f..1f || anchor.x !in 0f..1f) scene.stand()
                    else position.snapTo(anchor)
                }
            }
        }
        val status=when {
            sleeping -> stringResource(R.string.pixel_pet_sleeping)
            dancing -> stringResource(R.string.dancer_dancing)+" · "+stringResource(dance.label)
            else -> null
        }
        Canvas(Modifier.offset {
            val point=scene?.seatBounds?.let(::seatPosition) ?: position.value
            IntOffset((range.x*point.x).roundToInt(),(range.y*point.y).roundToInt())
        }
            .size(side).pointerInput(range) {
                detectDragGestures(onDragStart={ sleeping=false; perform(Gesture.DRAG) },
                    onDragEnd={ perform(Gesture.BOW) },onDragCancel={ perform(Gesture.BOW) }) { change,delta ->
                    change.consume()
                    val point=bounded(position.value+Offset(delta.x/range.x.coerceAtLeast(1f),delta.y/range.y.coerceAtLeast(1f)))
                    scope.launch { position.snapTo(point) }
                }
            }.semantics { contentDescription=name; if(status!=null) stateDescription=status }
            .combinedClickable(interactionSource=interactionSource,indication=null,role=Role.Button,onClickLabel=if(sleeping) wake else name,
                onLongClickLabel=stringResource(pet.sleep),
                onClick={
                    sleeping=false
                    if(!dancing) {
                        val choices=reactions+signature+Gesture.YOYO+Gesture.BUBBLES+Gesture.CHEER+Gesture.SEATED
                        if(idleGesture==Gesture.YOYO) perform(Gesture.CATCH)
                        else perform(choices[interaction%choices.size])
                    }
                    interaction++
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                },
                onDoubleClick={
                    sleeping=false
                    dance=Dance.entries[(dance.ordinal+1)%Dance.entries.size]
                    if(!dancing) perform(Gesture.SPIN)
                },
                onLongClick={ scene?.dusty=null; scene?.stand(); idleGesture=null; action=null; sleeping=!sleeping; haptics.performHapticFeedback(HapticFeedbackType.LongPress) })) {
            selectionLight(glowColor,glow.value)
            val active=dancing
            val gesture=when {
                active -> null
                scene?.seatId!=null -> Gesture.SEATED
                idleGesture==Gesture.SEATED -> null
                else -> idleGesture
            }
            val walk=gesture==Gesture.WALK || gesture==Gesture.RUN
            val phase=if(walk) gaitPhase%1f else idle.value
            val lift=if(active) abs(sin(beats*PI.toFloat())) else sin(phase*PI.toFloat())
            val direction=if(beats.toInt()%2==0) 1f else -1f
            val danceFrame=when(dance) {
                Dance.STEPS -> intArrayOf(0,1,2,7,0,5,6,7)
                Dance.HOPS -> intArrayOf(3,4,0,2,3,4,5,1)
                Dance.TWIRL -> intArrayOf(0,6,1,2,6,5,0,7)
                Dance.GROOVE -> intArrayOf(7,0,3,2,1,5,6,0)
            }[(beats*2f).toInt()%8]
            val step=when(gesture) {
                Gesture.FIREFLY,Gesture.LOOK_AROUND -> if(phase<.35f || phase>.8f) 0 else 2
                Gesture.FLOWER,Gesture.BUBBLES -> if(phase<.25f) 0 else 2
                Gesture.JUGGLE,Gesture.CHEER -> if(phase<.25f) 0 else if(phase<.75f) 1 else 2
                Gesture.BOW,Gesture.DREAM -> if(phase<.18f || phase>.87f) 0 else 3
                Gesture.HOP,Gesture.WAVE,Gesture.STRETCH -> if(phase<.12f || phase>.9f) 0 else pose
                Gesture.STARS -> if(phase<.35f) 3 else 0
                else -> pose
            }
            val actionFrame=when(gesture) {
                Gesture.CLAP -> if((phase*8).toInt()%2==0) 0 else 7
                Gesture.STAR_CATCH -> if(phase<.4f) 2 else if(phase<.72f) 4 else 7
                Gesture.SKIP -> if(phase<.5f) 2 else 5
                Gesture.CURTSY -> if(phase<.25f || phase>.8f) 7 else 3
                Gesture.STUMBLE -> if(phase<.33f) 0 else if(phase<.65f) 5 else 3
                Gesture.BALANCE -> if(phase<.3f || phase>.8f) 0 else 5
                Gesture.TIPTOE -> if(phase<.45f) 7 else 2
                Gesture.RIBBON -> if(phase<.25f) 0 else if(phase<.5f) 6 else if(phase<.75f) 2 else 1
                Gesture.CHEER -> if(phase<.25f) 3 else if(phase<.6f) 4 else 1
                Gesture.LOOK_AROUND -> if(phase in .35f..0.65f) 6 else null
                Gesture.STRETCH -> if(phase<.25f || phase>.78f) 7 else 1
                Gesture.JUGGLE -> if(phase<.12f || phase>.85f) 7 else if(phase<.5f) 0 else 1
                else -> null
            }
            val turn=when {
                gesture==Gesture.SPIN -> 360f*phase
                gesture==Gesture.COUGH -> 12f*abs(sin(phase*PI.toFloat()*3f))
                gesture==Gesture.INSPECT -> 8f*sin(phase*PI.toFloat()*2f)
                gesture==Gesture.SHY -> -6f*lift
                gesture==Gesture.WIPE -> 5f*sin(phase*PI.toFloat()*2f)
                gesture==Gesture.FIREFLY -> 10f*sin(phase*PI.toFloat()*4f)
                gesture==Gesture.STARS -> -7f*lift
                gesture==Gesture.RIBBON -> 14f*sin(phase*PI.toFloat()*4f)
                gesture==Gesture.JUGGLE -> 5f*sin(phase*PI.toFloat()*6f)
                gesture==Gesture.HIDE -> direction*12f*lift
                gesture==Gesture.STUMBLE -> 22f*lift
                gesture==Gesture.BALANCE -> 14f*sin(phase*PI.toFloat()*4f)
                gesture==Gesture.YOYO -> 4f*sin(phase*PI.toFloat()*6f)
                gesture==Gesture.LOOK_AROUND -> 12f*sin(phase*PI.toFloat()*2f)
                gesture==Gesture.CURTSY -> -7f*lift
                walk -> 4f*sin(phase*PI.toFloat()*2f)
                gesture==Gesture.BOW -> 12f*lift
                active && dance==Dance.TWIRL -> direction*lift*24f
                active -> direction*lift*6f
                gesture==Gesture.SEATED -> 0f
                sleeping -> 4f+phase*2f
                else -> (pet.dancer-2.5f)*2.5f*lift
            }
            val jump=when {
                active && dance==Dance.HOPS || gesture==Gesture.HOP -> .10f
                gesture==Gesture.RUN -> .025f
                gesture==Gesture.CHEER -> .065f
                gesture==Gesture.TIPTOE -> .045f
                gesture==Gesture.SKIP || gesture==Gesture.STAR_CATCH -> .075f
                gesture==Gesture.SEATED -> 0f
                gesture==Gesture.DREAM -> .035f
                active -> .045f
                sleeping -> .008f
                else -> .025f
            }
            val sway=when {
                active && dance==Dance.STEPS -> direction*.08f
                gesture==Gesture.WIPE -> .035f*sin(phase*PI.toFloat()*2f)
                gesture==Gesture.PEEK -> .065f*lift
                gesture==Gesture.HIDE -> (if(facingLeft) 1f else -1f)*.38f*lift
                gesture==Gesture.FIREFLY -> .065f*sin(phase*PI.toFloat()*4f)
                gesture==Gesture.STUMBLE -> .08f*lift
                gesture==Gesture.BALANCE -> .07f*sin(phase*PI.toFloat()*2f)
                gesture==Gesture.LOOK_AROUND -> .06f*sin(phase*PI.toFloat()*2f)
                else -> 0f
            }
            val mirror=if(active) beats.toInt()%8>=4 && dance!=Dance.GROOVE else
                facingLeft && (walk || gesture==Gesture.TOUCH || gesture==Gesture.INSPECT)
            val scale=when(gesture) {
                Gesture.SEATED -> .9f
                Gesture.SPIN -> .70f
                Gesture.JUGGLE,Gesture.STARS,Gesture.RIBBON,Gesture.BUBBLES,Gesture.FLOWER,
                Gesture.STUMBLE,Gesture.BALANCE -> .72f
                else -> .84f
            }
            val special=when(gesture) {
                Gesture.SHY,Gesture.COUGH -> 0
                Gesture.KISS -> 1
                Gesture.WIPE,Gesture.TOUCH -> 2
                Gesture.HIDE -> if(phase<.65f) 0 else null
                Gesture.YOYO,Gesture.CATCH -> 2
                else -> null
            }
            withTransform({
                translate(size.width*sway,-size.height*jump*lift)
                rotate(turn,center)
                scale(if(mirror) -scale else scale,scale*(1f+.025f*lift),center)
            }) {
                when {
                    active -> drawMotion(danceSheet,pet,danceFrame,true)
                    gesture==Gesture.SEATED -> drawDancer(seats,pet,seatedPose)
                    actionFrame!=null -> drawMotion(danceSheet,pet,actionFrame,true)
                    walk -> drawMotion(gaitSheet,pet,(phase*4f).toInt()%4+if(gesture==Gesture.RUN) 4 else 0,false)
                    special!=null -> drawDancer(gestures,pet,special)
                    else -> drawDancer(sheet,pet,step)
                }
            }
            if(gesture!=null) drawCharacterPlay(gesture,phase,glowColor)
            if(gesture==Gesture.KISS && phase>.28f) {
                val flight=(phase-.28f)/.72f
                val center=Offset(size.width*(.54f+.35f*flight),size.height*(.35f-.24f*flight))
                val r=size.width*(.045f+.04f*flight)
                val heart=Path().apply {
                    moveTo(center.x,center.y+r)
                    cubicTo(center.x-r*2,center.y-r*.5f,center.x-r*.5f,center.y-r*1.5f,center.x,center.y-r*.45f)
                    cubicTo(center.x+r*.5f,center.y-r*1.5f,center.x+r*2,center.y-r*.5f,center.x,center.y+r)
                }
                drawPath(heart,Color(0xffff6d98),alpha=1f-flight*flight)
            }
            if(gesture==Gesture.DREAM || gesture==Gesture.COUGH) {
                for(i in 0..2) {
                    val f=(phase+i/3f)%1f
                    val point=Offset(size.width*(.58f+.30f*f),size.height*(.34f-.26f*f))
                    val radius=size.width*(.015f+.045f*f)
                    drawCircle(Color.White,radius,point,alpha=.72f*(1f-f),style=Stroke(size.width*.009f))
                }
            }
        }
    }
}
