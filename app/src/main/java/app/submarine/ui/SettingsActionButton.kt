package app.submarine.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp

@Composable
internal fun SettingsActionButton(label: String, modifier:Modifier=Modifier, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.96f else 1f, tween(110), label = "Нажатие")
    Button(onClick = onClick, interactionSource = interaction, shape = RoundedCornerShape(16.dp),
        colors=ButtonDefaults.buttonColors(containerColor=frostedTint(MaterialTheme.colorScheme.primary,.9f)),
        modifier = modifier.cardBackdrop(16.dp).graphicsLayer { scaleX = scale; scaleY = scale }) { Text(label) }
}
