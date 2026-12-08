package app.submarine.push

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.submarine.R
import app.submarine.SubmarineApp
import app.submarine.SubmarineQrActivity
import app.submarine.ui.MediaDialogWithAction
import app.submarine.ui.frostedTint
import app.submarine.ui.popupBackdrop
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.launch

@Composable internal fun PushRelaySettings() {
    val context=LocalContext.current
    val relay=(context.applicationContext as SubmarineApp).pushRelay
    val scope=rememberCoroutineScope()
    val status by relay.status.collectAsStateWithLifecycle()
    var setup by remember { mutableStateOf(false) }
    var standard by remember { mutableStateOf(relay.standard!=null) }
    var ticketText by remember { mutableStateOf("") }
    var candidate by remember { mutableStateOf<RelayTicket?>(null) }
    var invalid by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val stateText=when(status.stage) {
        RelayStage.OFF -> R.string.push_off
        RelayStage.CONNECTING -> R.string.push_checking
        RelayStage.REGISTERED -> R.string.push_registered
        RelayStage.OFFLINE -> R.string.push_offline
        RelayStage.INCOMPATIBLE -> R.string.push_incompatible
        RelayStage.AUTH_FAILED -> R.string.push_auth_failed
        RelayStage.UNCONFIRMED -> R.string.push_unconfirmed
        RelayStage.REVOKE_PENDING -> R.string.push_revoke_pending
    }
    val firebaseText=when(status.firebase) {
        FirebaseStage.UNCONFIGURED -> R.string.push_firebase_unconfigured
        FirebaseStage.NO_PLAY_SERVICES -> R.string.push_firebase_no_play_services
        FirebaseStage.OFF -> R.string.push_firebase_off
        FirebaseStage.CHECKING -> R.string.push_firebase_checking
        FirebaseStage.TOKEN_READY -> R.string.push_firebase_token_ready
        FirebaseStage.UNAVAILABLE -> R.string.push_firebase_unavailable
    }
    fun resetSetup() { setup=false; ticketText=""; candidate=null; invalid=false }
    fun runAction(block:suspend ()->Unit) {
        scope.launch {
            busy=true
            try { block() } finally { busy=false }
        }
    }
    val scanPrompt=stringResource(R.string.push_scan_qr)
    val scanner=rememberLauncherForActivityResult(ScanContract()) { result ->
        val payload=result.contents ?: return@rememberLauncherForActivityResult
        val ticket=runCatching { relay.preview(relayTicketFromQr(payload),useStandard=false) }.getOrNull()
        ticketText=""
        candidate=ticket
        invalid=ticket==null
        if(ticket!=null && ticket.descriptor==relay.standard) {
            resetSetup()
            runAction { relay.enable(ticket) }
        } else if(ticket!=null) {
            standard=false
        }
    }
    Text(stringResource(R.string.push_title),style=MaterialTheme.typography.titleLarge)
    Text(stringResource(R.string.push_description),style=MaterialTheme.typography.bodyMedium)
    Text(stringResource(R.string.push_firebase_status,stringResource(firebaseText)),style=MaterialTheme.typography.bodyMedium)
    if(!relay.supported) {
        return
    }
    Row(verticalAlignment=Alignment.CenterVertically) {
        Text(stringResource(R.string.push_enable),Modifier.weight(1f))
        Switch(checked=status.enabled,onCheckedChange={ enabled ->
            if(enabled) setup=true else runAction { relay.disable() }
        },enabled=!busy)
    }
    Text(stringResource(R.string.push_relay_status,stringResource(stateText)),style=MaterialTheme.typography.bodyMedium)
    if(status.fingerprint.isNotBlank()) Text(stringResource(R.string.push_fingerprint,status.fingerprint),
        style=MaterialTheme.typography.bodySmall)
    FilledTonalButton(onClick={setup=true},enabled=!busy) { Text(stringResource(R.string.push_configure)) }
    if(status.enabled) FilledTonalButton(onClick={runAction { relay.check() }},enabled=!busy) {
        Text(stringResource(R.string.push_check))
    }
    if(status.enabled) {
        FilledTonalButton(onClick={relay.scheduleMaintenance(force=true)},enabled=!busy) { Text(stringResource(R.string.push_register_again)) }
        FilledTonalButton(onClick={runAction { relay.disable() }},enabled=!busy) { Text(stringResource(R.string.push_revoke)) }
    }
    if(setup) MediaDialogWithAction(::resetSetup,blurBehind=false) { interactive,dismiss ->
        val shape=RoundedCornerShape(26.dp)
        Surface(Modifier.padding(20.dp).widthIn(max=450.dp).fillMaxWidth().popupBackdrop(shape),shape=shape,
            color=frostedTint(MaterialTheme.colorScheme.surfaceContainerHigh)) {
            Column(Modifier.imePadding().verticalScroll(rememberScrollState()).padding(18.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.push_configure),style=MaterialTheme.typography.titleLarge)
                Row(verticalAlignment=Alignment.CenterVertically) {
                    RadioButton(standard,{standard=true;candidate=null;invalid=false},enabled=relay.standard!=null && interactive)
                    Text(stringResource(R.string.push_standard))
                }
                Row(verticalAlignment=Alignment.CenterVertically) {
                    RadioButton(!standard,{standard=false;candidate=null;invalid=false},enabled=interactive)
                    Text(stringResource(R.string.push_custom))
                }
                if(relay.standard==null) Text(stringResource(R.string.push_no_standard),style=MaterialTheme.typography.bodySmall)
                FilledTonalButton(onClick={
                    candidate=null
                    invalid=false
                    scanner.launch(ScanOptions().setCaptureActivity(SubmarineQrActivity::class.java)
                        .setDesiredBarcodeFormats(ScanOptions.QR_CODE).setPrompt(scanPrompt)
                        .setBeepEnabled(false).setOrientationLocked(false))
                },enabled=interactive && !busy) { Text(scanPrompt) }
                OutlinedTextField(ticketText,{ticketText=it.take(16_384);candidate=null;invalid=false},Modifier.fillMaxWidth(),
                    label={Text(stringResource(R.string.push_ticket))},singleLine=true,visualTransformation=PasswordVisualTransformation(),
                    enabled=interactive)
                if(invalid) Text(stringResource(R.string.push_incompatible),color=MaterialTheme.colorScheme.error)
                val ticket=candidate
                if(ticket!=null) {
                    Text(stringResource(R.string.push_trust_hint),style=MaterialTheme.typography.bodyMedium)
                    Text(stringResource(R.string.push_fingerprint,ticket.descriptor.fingerprint()),style=MaterialTheme.typography.bodySmall)
                }
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp,Alignment.End)) {
                    FilledTonalButton(onClick={dismiss(null)}) { Text(stringResource(R.string.ui_cancellation)) }
                    Button(enabled=(candidate!=null || ticketText.isNotBlank()) && interactive,onClick={
                        if(ticket!=null) dismiss { runAction { relay.enable(ticket) } }
                        else {
                            candidate=runCatching { relay.preview(ticketText,standard) }.getOrNull()
                            invalid=candidate==null
                        }
                    }) { Text(stringResource(if(ticket==null) R.string.push_verify_ticket else R.string.push_confirm)) }
                }
            }
        }
    }
}
