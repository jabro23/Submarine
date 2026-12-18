package app.submarine.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.Flow

internal fun Modifier.conversationControlShadow(shape:Shape):Modifier =
    shadow(4.dp,shape,clip=false,ambientColor=Color.Black.copy(alpha=.42f),spotColor=Color.Black.copy(alpha=.48f))

@Composable internal fun Modifier.conversationControlBackdrop(
    shape:Shape=CircleShape,backdrop:ScrolledBackdrop?=LocalScrolledBackdrop.current
):Modifier = conversationControlShadow(shape).draftChipBackdrop(shape,backdrop)

@Composable internal fun Modifier.floatingConversationPanel(shape:Shape,backdrop:ScrolledBackdrop?,opacity:Float,
    presses:Flow<Unit>?=null):Modifier =
    clip(shape).cardBackdrop(shape,scroll=backdrop,panelTint=conversationPanelColor(opacity,floating=true))
        .composerActionFlash(enabled=true,ink=MaterialTheme.colorScheme.onSurface,fillPanel=true,presses=presses)

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun ConversationPanelIndication(floating:Boolean,content:@Composable ()->Unit) {
    if(floating) CompositionLocalProvider(LocalRippleConfiguration provides null,content=content)
    else content()
}

@Composable internal fun conversationPanelColor(opacity:Float,floating:Boolean=false):androidx.compose.ui.graphics.Color {
    val colors=MaterialTheme.colorScheme
    val tint=if((floating || opacity<1f) && LocalBlurRadius.current>0f && colors.surface.luminance()<.5f) colors.floatingSurface else colors.surface
    return tint.copy(alpha=opacity)
}

@Composable internal fun ConversationHeaderPart(floating:Boolean,backdrop:ScrolledBackdrop?,opacity:Float,
    modifier:Modifier=Modifier,circle:Boolean=false,spacing:Dp=0.dp,content:@Composable RowScope.()->Unit) {
    val shape=if(circle) CircleShape else RoundedCornerShape(24.dp)
    val surface=if(!floating) Modifier else Modifier.fillMaxHeight()
        .conversationControlShadow(shape).floatingConversationPanel(shape,backdrop,opacity)
    Row(modifier.then(surface),verticalAlignment=Alignment.CenterVertically,
        horizontalArrangement=Arrangement.spacedBy(spacing)) {
        ConversationPanelIndication(floating) { content() }
    }
}

@Composable internal fun ConversationBackBadge(count:Int,red:Boolean,content:@Composable ()->Unit) {
    var lastCount by androidx.compose.runtime.remember { androidx.compose.runtime.mutableIntStateOf(count) }
    androidx.compose.runtime.SideEffect { if(count>0) lastCount=count }
    Box {
        content()
        androidx.compose.animation.AnimatedVisibility(count>0,Modifier.align(Alignment.TopEnd).offset(x=2.dp,y=(-2).dp),
            enter=androidx.compose.animation.fadeIn()+androidx.compose.animation.scaleIn(initialScale=.75f),
            exit=androidx.compose.animation.fadeOut()+androidx.compose.animation.scaleOut(targetScale=.75f)) {
            val displayed=if(count>0) count else lastCount
            val description=androidx.compose.ui.res.stringResource(app.submarine.R.string.other_conversations_unread,displayed)
            app.submarine.UnreadBadge(displayed,red,modifier=Modifier.clearAndSetSemantics { contentDescription=description },compact=true)
        }
    }
}
internal fun TextStyle.withHeaderLineHeight(compact:Boolean):TextStyle =
    if(compact) copy(lineHeight=fontSize*1.16f) else this

@Composable internal fun ConversationChromePreview(floating:Boolean) {
    val shape=RoundedCornerShape(22.dp)
    Column(Modifier.fillMaxWidth().padding(horizontal=16.dp).clip(shape)
        .background(MaterialTheme.colorScheme.surfaceVariant).padding(10.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth().then(if(floating) Modifier else Modifier.clip(shape)
            .background(MaterialTheme.colorScheme.surface)),horizontalArrangement=Arrangement.spacedBy(5.dp)) {
            val surface=if(floating) Modifier.conversationControlShadow(shape).background(MaterialTheme.colorScheme.surface,shape) else Modifier
            Box(surface.size(32.dp),contentAlignment=Alignment.Center) { Text("‹") }
            Box(Modifier.weight(1f).then(surface).height(32.dp),contentAlignment=Alignment.Center) { Text("Submarine") }
            Box(surface.size(32.dp),contentAlignment=Alignment.Center) { Text("⋮") }
        }
        Box(Modifier.fillMaxWidth(.56f).height(12.dp).clip(shape).background(MaterialTheme.colorScheme.primary.copy(alpha=.28f)))
        Box((if(floating) Modifier.padding(horizontal=5.dp) else Modifier).fillMaxWidth().height(29.dp)
            .clip(shape).background(MaterialTheme.colorScheme.surface))
    }
}
