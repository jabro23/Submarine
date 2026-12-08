package app.submarine.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.submarine.R.string as Strings
import kotlinx.coroutines.delay

@Composable
internal fun VkSignOutDialog(close: () -> Unit, signOut: () -> Unit) {
    val countdownSeconds = 3
    var seconds by remember { mutableIntStateOf(countdownSeconds) }
    val progress by animateFloatAsState(
        targetValue = seconds.toFloat() / countdownSeconds,
        animationSpec = tween(280),
        label = "VK sign-out countdown"
    )
    LaunchedEffect(Unit) {
        repeat(countdownSeconds) {
            delay(1_000)
            seconds--
        }
    }

    MediaDialogWithAction(close,blurBehind=false) { active, dismiss ->
        val shape=RoundedCornerShape(28.dp)
        Surface(
            Modifier.padding(20.dp).widthIn(max = 420.dp).fillMaxWidth().popupBackdrop(shape),
            shape = shape,
            color = frostedTint(MaterialTheme.colorScheme.surfaceContainerHigh)
        ) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(stringResource(Strings.vk_confirm_sign_out), style = MaterialTheme.typography.titleLarge)
                Text(
                    stringResource(Strings.vk_confirm_sign_out_hint),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium
                )
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.error,
                    drawStopIndicator = {}
                )
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp, androidx.compose.ui.Alignment.End)
                ) {
                    FilledTonalButton(
                        onClick = { dismiss(null) },
                        enabled = active,
                        shape = RoundedCornerShape(18.dp)
                    ) { Text(stringResource(Strings.ui_cancel)) }
                    Button(
                        onClick = { dismiss(signOut) },
                        enabled = active && seconds == 0,
                        shape = RoundedCornerShape(18.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError
                        )
                    ) {
                        Text(
                            if (seconds > 0) stringResource(Strings.vk_sign_out_countdown, seconds)
                            else stringResource(Strings.vk_sign_out)
                        )
                    }
                }
            }
        }
    }
}
