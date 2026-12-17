package app.submarine.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

@Composable
internal fun EmptyHistoryNotice(visible: Boolean, text: String, modifier: Modifier = Modifier) {
    val visibility=remember { MutableTransitionState(false) }
    visibility.targetState=visible
    AnimatedVisibility(
        visibleState=visibility,
        modifier=modifier,
        enter=fadeIn(tween(240))+slideInVertically(tween(240)) { it/4 },
        exit=fadeOut(tween(180))+slideOutVertically(tween(180)) { -it/4 }
    ) {
        Box(Modifier.fillMaxWidth(),contentAlignment=Alignment.Center) {
            EmptyHistorySurface(Modifier.padding(horizontal=20.dp)) {
                Text(text,Modifier.padding(horizontal=16.dp,vertical=10.dp),
                    textAlign=TextAlign.Center,style=MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
internal fun EmptyHistorySurface(modifier:Modifier=Modifier,content:@Composable ()->Unit) {
    val shape=RoundedCornerShape(22.dp)
    Surface(
        modifier=modifier.cardBackdrop(shape),
        shape=shape,
        color=frostedTint(MaterialTheme.colorScheme.surfaceContainerHigh,.72f),
        contentColor=MaterialTheme.colorScheme.onSurfaceVariant,
        content=content
    )
}
