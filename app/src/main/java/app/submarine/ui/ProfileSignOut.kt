package app.submarine.ui

import android.os.SystemClock
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.submarine.R
import kotlinx.coroutines.delay

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun ProfileSignOutDialog(close:()->Unit,forget:Boolean=false,signOut:()->Unit) {
    val duration=DESTRUCTIVE_CONFIRMATION_SECONDS*1000L
    val deadline=remember { SystemClock.elapsedRealtime()+duration }
    val remaining by produceState(duration,deadline) {
        while(value>0L) {
            value=(deadline-SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            if(value>0L) delay(minOf(200L,value))
        }
    }
    val progress by animateFloatAsState(remaining.toFloat()/duration,tween(210),label="Profile sign-out countdown")
    val shape=RoundedCornerShape(28.dp)
    MediaDialogWithAction(close,blurBehind=false) { interactive,dismiss ->
        Surface(Modifier.safeDrawingPadding().padding(horizontal=20.dp,vertical=12.dp)
            .widthIn(max=420.dp).fillMaxWidth().popupBackdrop(shape,minimumBlur=10.dp),
            shape=shape,color=frostedTint(MaterialTheme.colorScheme.surfaceContainerHigh,.9f)) {
            Column(Modifier.padding(20.dp),verticalArrangement=Arrangement.spacedBy(14.dp)) {
                val scroll=rememberScrollState()
                Column(Modifier.weight(1f,fill=false).fillMaxWidth().verticalEdgeFade(scroll).verticalScroll(scroll),
                    verticalArrangement=Arrangement.spacedBy(14.dp)) {
                    Text(stringResource(if (forget) R.string.profile_forget_question else R.string.profile_sign_out_question),style=MaterialTheme.typography.titleLarge)
                    Text(stringResource(if (forget) R.string.profile_forget_message else R.string.profile_sign_out_message),style=MaterialTheme.typography.bodyMedium)
                    LinearProgressIndicator(progress={progress},modifier=Modifier.fillMaxWidth(),
                        color=MaterialTheme.colorScheme.error,drawStopIndicator={})
                }
                FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp,Alignment.End),
                    modifier=Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick={dismiss(null)},enabled=interactive) { Text(stringResource(R.string.ui_cancel)) }
                    Button(onClick={if(SystemClock.elapsedRealtime()>=deadline) dismiss(signOut)},
                        enabled=interactive && remaining==0L,
                        colors=ButtonDefaults.buttonColors(containerColor=MaterialTheme.colorScheme.error,
                            contentColor=MaterialTheme.colorScheme.onError)) {
                        Text(if(remaining==0L) stringResource(if (forget) R.string.profile_forget else R.string.profile_sign_out)
                            else stringResource(if (forget) R.string.profile_forget_countdown else R.string.profile_sign_out_countdown,
                                ((remaining+999)/1000).toInt()))
                    }
                }
            }
        }
    }
}

@Composable internal fun SignedOutProfileScreen(continueProfile:()->Unit) {
    Surface(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp),contentAlignment=Alignment.Center) {
            Column(Modifier.widthIn(max=360.dp),horizontalAlignment=Alignment.CenterHorizontally,
                verticalArrangement=Arrangement.spacedBy(14.dp)) {
                Text(stringResource(R.string.profile_signed_out),style=MaterialTheme.typography.headlineSmall,textAlign=TextAlign.Center)
                Button(onClick=continueProfile) { Text(stringResource(R.string.profile_sign_in)) }
            }
        }
    }
}
