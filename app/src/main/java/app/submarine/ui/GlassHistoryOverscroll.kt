package app.submarine.ui

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.OverscrollEffect
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.rememberOverscrollEffect
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

@Composable internal fun rememberGlassHistoryOverscroll(backdrop:ScrolledBackdrop?):OverscrollEffect? {
    val limit=with(LocalDensity.current) { 36.dp.toPx() }
    return if(backdrop!=null && LocalGlassStyle.current!=app.submarine.core.GlassStyle.CLASSIC) {
        remember(limit) { GlassHistoryOverscroll(limit) }
    } else rememberOverscrollEffect()
}

internal fun Modifier.placeHistoryOverscroll(effect:OverscrollEffect?):Modifier =
    if(effect is GlassHistoryOverscroll) offset { IntOffset(0,effect.displacement.roundToInt()) } else this

private class GlassHistoryOverscroll(private val limit:Float):OverscrollEffect {
    var displacement by mutableFloatStateOf(0f)
        private set
    override val isInProgress get()=abs(displacement)>=.5f
    override val node=object:Modifier.Node() {}

    override fun applyToScroll(delta:Offset,source:NestedScrollSource,performScroll:(Offset)->Offset):Offset {
        if(source!=NestedScrollSource.UserInput) return performScroll(delta)
        val restoring=if(displacement*delta.y<0f) sign(delta.y)*minOf(abs(delta.y),abs(displacement)/DAMPING) else 0f
        displacement+=restoring*DAMPING
        val consumed=performScroll(delta-Offset(0f,restoring))
        val remainder=delta.y-restoring-consumed.y
        val before=displacement
        displacement=(before+remainder*DAMPING).coerceIn(-limit,limit)
        return consumed+Offset(0f,restoring+(displacement-before)/DAMPING)
    }

    override suspend fun applyToFling(velocity:Velocity,performFling:suspend (Velocity)->Velocity) {
        try {
            performFling(if(isInProgress) Velocity(velocity.x,0f) else velocity)
            if(isInProgress) animate(displacement,0f,animationSpec=spring(stiffness=420f)) { value,_ -> displacement=value }
        } finally {
            displacement=0f
        }
    }

    private companion object { const val DAMPING=.32f }
}
