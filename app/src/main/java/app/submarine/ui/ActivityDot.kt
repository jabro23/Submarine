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

internal val ActivityDotSize=14.dp
private val directActivityColor=Color(0xff29b6f6)

@Composable internal fun BoxScope.DirectAvatarRing(active:Boolean) {
    val opacity by androidx.compose.animation.core.animateFloatAsState(
        if(active) 1f else 0f,tween(240),label="Direct connection ring")
    if(opacity>0f) {
        Box(Modifier.matchParentSize().border(2.dp,directActivityColor.copy(alpha=opacity),CircleShape))
    }
}
internal val LocalActivityTimes=compositionLocalOf<Map<String,Long>?> { null }

internal fun activityLevel(age:Long)=when {
    age<RECENT_ACTIVITY_MS -> 2
    age<IDLE_ACTIVITY_MS -> 1
    else -> 0
}

@Composable internal fun ActivityDot(last:Long,modifier:Modifier=Modifier,animateChanges:Boolean=true,direct:Boolean=false,online:Boolean=false) {
    var level by remember(last) { mutableIntStateOf(activityLevel((System.currentTimeMillis()-last).coerceAtLeast(0))) }
    LaunchedEffect(last) {
        val start=last.coerceAtMost(System.currentTimeMillis())
        while(true) {
            val age=(System.currentTimeMillis()-start).coerceAtLeast(0)
            level=activityLevel(age)
            if(level==0) break
            delay((if(level==2) RECENT_ACTIVITY_MS else IDLE_ACTIVITY_MS)-age)
        }
    }
    val effectiveLevel=if(online) 2 else level
    val target=if(direct) directActivityColor else when(effectiveLevel) {2->Color(0xff38b86d);1->Color(0xffe3af39);else->Color(0xff879099)}
    val color=if(animateChanges) animateColorAsState(target,tween(600),label="activity").value else target
    val directLabel=androidx.compose.ui.res.stringResource(app.submarine.R.string.direct_transfer)
    Box(modifier.size(ActivityDotSize).background(color,CircleShape).border(1.dp,MaterialTheme.colorScheme.surface,CircleShape).semantics {
        contentDescription=if(direct) directLabel else when(effectiveLevel) {2->"Активность за последние 5 минут";1->"Активность за последние 15 минут";else->"Нет недавней активности"}
    })
}
