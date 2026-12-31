package app.submarine.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal fun scrollDateLabel(day: LocalDate, today: LocalDate, locale: Locale): String = when(day) {
    today -> "Сегодня"
    today.minusDays(1) -> "Вчера"
    else -> day.format(DateTimeFormatter.ofPattern("d MMMM",locale))
}

@Composable internal fun HistoryScrollDate(list: LazyListState, modifier: Modifier=Modifier, hidden: Boolean=false, timeAt: (Int) -> Long?) {
    val latestTime by rememberUpdatedState(timeAt)
    var date by remember(list) { mutableStateOf<LocalDate?>(null) }
    var visible by remember(list) { mutableStateOf(false) }
    LaunchedEffect(list,hidden) {
        if(hidden) { visible=false; return@LaunchedEffect }
        snapshotFlow {
            if(!list.isScrollInProgress) null
            else list.layoutInfo.visibleItemsInfo.firstNotNullOfOrNull { latestTime(it.index) }
                ?.let { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDate() }
        }.collectLatest { day ->
            if(day!=null) {
                date=day
                visible=true
            } else {
                delay(950)
                visible=false
            }
        }
    }
    AnimatedVisibility(visible,modifier,enter=fadeIn(tween(190)),exit=fadeOut(tween(210))) {
        val obstacles=LocalPlayerObstacles.current
        val dateLayer=rememberScrolledBackdrop(obstacles!=null && LocalBlurRadius.current>0f)
        DisposableEffect(obstacles,dateLayer) {
            obstacles?.historyDate=dateLayer
            onDispose { if(obstacles?.historyDate===dateLayer) obstacles?.historyDate=null }
        }
        Surface(modifier=Modifier.captureScrolledBackdrop(dateLayer).cardBackdrop(24.dp),shape=RoundedCornerShape(24.dp),color=frostedTint(MaterialTheme.colorScheme.floatingSurface),
            contentColor=MaterialTheme.colorScheme.onSurface,shadowElevation=4.dp) {
            AnimatedContent(date,contentAlignment=Alignment.Center,transitionSpec={
                (fadeIn(tween(175)) togetherWith fadeOut(tween(135))).using(SizeTransform { _,_->tween(180) })
            },label="Дата переписки") { day ->
                val label=day?.let {scrollDateLabel(it,LocalDate.now(),Locale.forLanguageTag("ru"))}.orEmpty()
                Text(label,Modifier.padding(horizontal=13.dp,vertical=5.dp),style=MaterialTheme.typography.labelMedium)
            }
        }
    }
}
