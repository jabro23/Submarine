package app.submarine.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.submarine.R.string as Strings

@Composable
internal fun DirectTypingIndicator(compact:Boolean=false) {
    val motion = rememberInfiniteTransition(label = "Typing pencil")
    val offset by motion.animateFloat(-1f, 1f, infiniteRepeatable(tween(520), RepeatMode.Reverse), label = "Pencil stroke")
    val color = MaterialTheme.colorScheme.primary
    val labelScroll=rememberScrollState()
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(width=21.dp,height=15.dp),contentAlignment=Alignment.Center) {
            Icon(Icons.Outlined.Edit,contentDescription=null,tint=color,
                modifier=Modifier.size(15.dp).graphicsLayer { translationX=(3*offset).dp.toPx() })
        }
        Text(stringResource(Strings.status_typing),
            modifier=Modifier.horizontalEdgeFade(labelScroll).horizontalScroll(labelScroll,enabled=false),
            color=color,style=MaterialTheme.typography.labelMedium.withHeaderLineHeight(compact),maxLines=1,softWrap=false)
    }
}
