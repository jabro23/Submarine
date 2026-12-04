package app.submarine.ui
import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.CallMade
import androidx.compose.material.icons.automirrored.outlined.CallReceived
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.submarine.core.*
import java.text.SimpleDateFormat
import java.util.*
@Composable fun CallHistoryBubble(call: CallLog) {
    Row(Modifier.fillMaxWidth(),horizontalArrangement = if(call.incoming) Arrangement.Start else Arrangement.End) {
        val shape=RoundedCornerShape(22.dp)
        val tint=MaterialTheme.colorScheme.surfaceContainerHigh
        Surface(shape=shape,color=tint.copy(alpha=if(LocalCardBackdrop.current!=null) .68f else .82f),
            modifier=Modifier.widthIn(max=300.dp).cardBackdrop(shape)) {
            Row(Modifier.width(IntrinsicSize.Max).padding(start = 12.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(if(call.incoming) Icons.AutoMirrored.Outlined.CallReceived else Icons.AutoMirrored.Outlined.CallMade,null,tint = if(call.connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(if(call.incoming) stringResource(LocalizedStrings.ui_incoming_call) else stringResource(LocalizedStrings.ui_outgoing_call),style = MaterialTheme.typography.titleSmall)
                    Text(if(call.connected) stringResource(LocalizedStrings.ui_conversation_1_s, callDuration(call.durationSeconds)) else call.result,style = MaterialTheme.typography.bodySmall)
                    Text(SimpleDateFormat("dd.MM.yyyy · HH:mm",Locale.getDefault()).format(Date(call.timestamp)),style = MaterialTheme.typography.labelSmall,color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
