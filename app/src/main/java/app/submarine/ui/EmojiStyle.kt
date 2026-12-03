package app.submarine.ui
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp

@Composable fun EmojiGlyph(emoji: String) { Text(emoji,fontSize = 26.sp) }
internal val LocalMessageTextRight=androidx.compose.runtime.compositionLocalOf { false }

@Composable fun androidx.compose.foundation.layout.ColumnScope.EmojiText(text: String,modifier: Modifier = Modifier,style: TextStyle = LocalTextStyle.current) {
    val right=LocalMessageTextRight.current
    val measurer=rememberTextMeasurer()
    val textStyle=LocalTextStyle.current.merge(style).copy(textAlign=if(right) TextAlign.Right else TextAlign.Left)
    Text(text,modifier.align(if(right) androidx.compose.ui.Alignment.End else androidx.compose.ui.Alignment.Start).layout { child,bounds ->
        val fitted=if(bounds.hasBoundedWidth && child.maxIntrinsicWidth(bounds.maxHeight)>bounds.maxWidth) {
            val lines=measurer.measure(text,style=textStyle,constraints=bounds)
            val longest=(0 until lines.lineCount).maxOf { lines.getLineRight(it)-lines.getLineLeft(it) }
            bounds.copy(maxWidth=kotlin.math.ceil(longest).toInt().coerceIn(bounds.minWidth,bounds.maxWidth))
        } else bounds
        val placeable=child.measure(fitted)
        layout(placeable.width,placeable.height) { placeable.place(0,0) }
    },style=textStyle)
}
