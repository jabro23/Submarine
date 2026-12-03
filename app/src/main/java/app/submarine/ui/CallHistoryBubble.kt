package app.submarine.ui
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
        Surface(shape = RoundedCornerShape(22.dp),color = MaterialTheme.colorScheme.surfaceContainer,modifier = Modifier.widthIn(max = 300.dp)) {
            Row(Modifier.width(IntrinsicSize.Max).padding(start = 12.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(if(call.incoming) Icons.AutoMirrored.Outlined.CallReceived else Icons.AutoMirrored.Outlined.CallMade,null,tint = if(call.connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(if(call.incoming) "Входящий звонок" else "Исходящий звонок",style = MaterialTheme.typography.titleSmall)
                    Text(if(call.connected) "Разговор · ${callDuration(call.durationSeconds)}" else call.result,style = MaterialTheme.typography.bodySmall)
                    Text(SimpleDateFormat("dd.MM.yyyy · HH:mm",Locale.getDefault()).format(Date(call.timestamp)),style = MaterialTheme.typography.labelSmall,color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
