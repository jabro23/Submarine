package app.submarine.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import app.submarine.core.*
import kotlinx.coroutines.delay

internal val LocalActivityTimes=compositionLocalOf<Map<String,Long>?> { null }

@Composable internal fun ActivityDot(last:Long,modifier:Modifier=Modifier) {
    var level by remember { mutableIntStateOf(-1) }
    LaunchedEffect(last) {
        val start=last.coerceAtMost(System.currentTimeMillis())
        while(true) {
            val age=(System.currentTimeMillis()-start).coerceAtLeast(0)
            level=when { age<RECENT_ACTIVITY_MS -> 2; age<IDLE_ACTIVITY_MS -> 1; else -> 0 }
            if(level==0) break
            delay((if(level==2) RECENT_ACTIVITY_MS else IDLE_ACTIVITY_MS)-age)
        }
    }
    val color by animateColorAsState(when(level) {2->Color(0xff38b86d);1->Color(0xffe3af39);0->Color(0xff879099);else->Color.Transparent},tween(600),label="activity")
    Box(modifier.size(14.dp).background(color,CircleShape).border(1.dp,MaterialTheme.colorScheme.surface,CircleShape).semantics {
        contentDescription=when(level) {2->"Активность за последние 5 минут";1->"Активность за последние 15 минут";else->"Нет недавней активности"}
    })
}
