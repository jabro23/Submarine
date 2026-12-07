package app.submarine.ui

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ScreenLockPortrait
import androidx.compose.material.icons.outlined.ScreenRotation
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.submarine.R

@Composable internal fun RotationShortcut(enabled:Boolean,toggle:()->Unit) {
    val colors=MaterialTheme.colorScheme
    FilledTonalIconButton(
        onClick=toggle,
        modifier=Modifier.size(48.dp).cardBackdrop(CircleShape),
        colors=IconButtonDefaults.filledTonalIconButtonColors(
            containerColor=frostedTint(if(enabled) colors.secondaryContainer else colors.surfaceContainerHigh),
            contentColor=if(enabled) colors.onSecondaryContainer else colors.onSurface
        )
    ) {
        Icon(
            if(enabled) Icons.Outlined.ScreenRotation else Icons.Outlined.ScreenLockPortrait,
            stringResource(if(enabled) R.string.rotation_turn_off else R.string.rotation_turn_on),
            Modifier.size(21.dp)
        )
    }
}
