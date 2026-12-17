package app.submarine.ui

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.submarine.R
import app.submarine.core.VaultState
import kotlinx.coroutines.delay
import kotlin.math.roundToLong

internal val VaultState.requestedScreenOrientation:Int
    get()=when {
        !autoRotateScreen -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        forceAutoRotateScreen -> ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
        else -> ActivityInfo.SCREEN_ORIENTATION_FULL_USER
    }

internal fun forcedOrientationForAngle(degrees:Int,naturalLandscape:Boolean):Int? {
    if(degrees !in 0..359) return null
    val quarter=(degrees+45)/90
    // Keep the previous orientation in the gaps around diagonal angles.
    if(kotlin.math.abs(degrees-quarter*90)>30) return null
    return if(naturalLandscape) when(quarter%4) {
        0 -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        1 -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        2 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
        else -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
    } else when(quarter%4) {
        0 -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        1 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
        2 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
        else -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
    }
}

internal data class LandscapeConversation(val id:String,val group:Boolean)

@Composable internal fun rememberOpenGroupSidebarUnread(groupId:String?,unread:Int):Int {
    val hasUnread=groupId!=null && unread>0
    var settled by remember(groupId,hasUnread) { mutableStateOf(false) }
    LaunchedEffect(groupId,hasUnread) {
        if(hasUnread) {
            // The open group can mark visible messages read after the sidebar observes the update.
            delay(650)
            settled=true
        }
    }
    return if(settled) unread else 0
}

internal val LocalLandscapeCategoryEditor = staticCompositionLocalOf<MutableState<Boolean>?> { null }

internal fun useLandscapeConversations(orientation:Int,widthDp:Int):Boolean =
    orientation==Configuration.ORIENTATION_LANDSCAPE && widthDp>=540

internal fun displayTurnDegrees(previous:Int,current:Int):Int {
    val steps=current-previous
    return when {
        steps>2 -> (steps-4)*90
        steps< -2 -> (steps+4)*90
        else -> steps*90
    }
}

internal fun helmTurnStartDelayMillis(rotationDurationMillis:Int,transitionScale:Float):Long {
    val scale=if(transitionScale.isFinite()) transitionScale.coerceAtLeast(0f) else 1f
    // Leave the last part of the window transition to overlap the first part of the helm turn.
    return (rotationDurationMillis * scale * .78f).roundToLong()
}

@Composable internal fun LandscapeConversations(
    selected:LandscapeConversation?,
    showConversation:Boolean,
    categoryBlurRadius:Float=0f,
    contacts:@Composable ()->Unit,
    conversation:@Composable (LandscapeConversation,Boolean,Boolean)->Unit
) {
    val entrance=remember { Animatable(0f) }
    LaunchedEffect(Unit) { entrance.animateTo(1f,tween(220)) }
    val blocked=!showConversation && selected!=null
    val settingsOverlay=animateFloatAsState(if(blocked) 1f else 0f,tween(300),label="Conversation behind settings")
    val categoryEditor = remember { mutableStateOf(false) }
    val categoryOverlay = animateFloatAsState(
        if (categoryEditor.value) categoryBlurRadius.coerceIn(0f,26f) else 0f,
        tween(220), label = "Conversation behind category editor")
    val focus=LocalFocusManager.current
    LaunchedEffect(blocked) { if(blocked) focus.clearFocus(force=true) }
    val startInsets=WindowInsets.safeDrawing.only(WindowInsetsSides.Start)
    val endInsets=WindowInsets.safeDrawing.only(WindowInsetsSides.End)
    val direction=LocalLayoutDirection.current
    val startPadding=startInsets.asPaddingValues().calculateStartPadding(direction)
    val endPadding=endInsets.asPaddingValues().calculateEndPadding(direction)
    val divider=1.dp
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val usableWidth=(maxWidth-startPadding-endPadding-divider).coerceAtLeast(0.dp)
        Row(Modifier.fillMaxSize()) {
            Box(Modifier.width(startPadding+usableWidth*.39f).fillMaxHeight().clipToBounds()
                .consumeWindowInsets(endInsets)) {
                CompositionLocalProvider(LocalLandscapeCategoryEditor provides categoryEditor, content = contacts)
            }
            Box(Modifier.width(divider).fillMaxHeight().background(MaterialTheme.colorScheme.outlineVariant))
            Box(Modifier.weight(1f).fillMaxHeight().clipToBounds().background(MaterialTheme.colorScheme.background)
                .consumeWindowInsets(startInsets)) {
                val blockedContent=if(blocked) Modifier.clearAndSetSemantics {}.onPreviewKeyEvent { true } else Modifier
                AnimatedContent(selected,Modifier.fillMaxSize().then(blockedContent).graphicsLayer {
                    alpha=entrance.value
                    translationX=(1f-entrance.value)*size.width*.04f
                    val blurRadius=maxOf(26.dp.toPx()*settingsOverlay.value, categoryOverlay.value.dp.toPx())
                    renderEffect=if(blurRadius>.25f) BlurEffect(blurRadius,blurRadius,TileMode.Clamp) else null
                },transitionSpec={
                    (fadeIn(tween(220)) togetherWith fadeOut(tween(220))).using(null)
                },label="Landscape conversation") { conversationRoute ->
                    if(conversationRoute==null && showConversation) {
                        Box(Modifier.fillMaxSize().windowInsetsPadding(endInsets).padding(24.dp),contentAlignment=Alignment.Center) {
                            Text(stringResource(R.string.landscape_select_conversation),textAlign=TextAlign.Center,
                                color=MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    } else if(conversationRoute!=null) {
                        val settled=transition.currentState==androidx.compose.animation.EnterExitState.Visible &&
                            transition.targetState==androidx.compose.animation.EnterExitState.Visible
                        conversation(conversationRoute,showConversation && conversationRoute==selected,settled)
                    }
                }
                val blockTouches=if(blocked) Modifier.pointerInput(Unit) {
                    awaitPointerEventScope {
                        while(true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                    }
                } else Modifier
                Box(Modifier.matchParentSize().then(blockTouches).drawBehind {
                    drawRect(Color.Black,alpha=settingsOverlay.value*.56f)
                })
            }
        }
    }
}
