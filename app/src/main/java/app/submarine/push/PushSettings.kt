package app.submarine.push

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.submarine.BuildConfig
import app.submarine.R
import app.submarine.SubmarineApp
import app.submarine.SubmarineQrActivity
import app.submarine.ui.MediaDialogWithAction
import app.submarine.ui.frostedTint
import app.submarine.ui.popupBackdrop
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable internal fun PushRelaySettings(compact:Boolean=false,showSwitch:Boolean=!compact) {
    val context=LocalContext.current
    val app=context.applicationContext as SubmarineApp
    val relay=app.pushRelay
    val pairing by app.pushPairing.state.collectAsStateWithLifecycle()
    val scope=rememberCoroutineScope()
    val status by relay.status.collectAsStateWithLifecycle()
    val settings by app.repository.state.collectAsStateWithLifecycle()
    if(compact && !relay.supported) return
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    val notifications=remember(context) { NotificationManagerCompat.from(context) }
    var notificationsAllowed by remember { mutableStateOf(notifications.areNotificationsEnabled()) }
    DisposableEffect(lifecycle,notifications) {
        val observer=LifecycleEventObserver { _,event ->
            if(event==Lifecycle.Event.ON_RESUME) notificationsAllowed=notifications.areNotificationsEnabled()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    var setup by remember { mutableStateOf(false) }
    var standard by remember { mutableStateOf(relay.standard!=null) }
    var ticketText by remember { mutableStateOf("") }
    var candidate by remember { mutableStateOf<RelayTicket?>(null) }
    var invalid by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var enabling by remember { mutableStateOf(false) }
    var actionFailed by remember { mutableStateOf(false) }
    var details by remember { mutableStateOf(false) }
    var manual by remember { mutableStateOf(false) }
    val standardPairing=relay.standard!=null && BuildConfig.PUSH_PAIRING_OPERATOR.isNotEmpty() &&
        app.repository.identity.id!=BuildConfig.PUSH_PAIRING_OPERATOR
    val stateText=when(status.stage) {
        RelayStage.OFF -> R.string.push_off
        RelayStage.CONNECTING -> R.string.push_checking
        RelayStage.REGISTERED -> R.string.push_registered
        RelayStage.OFFLINE -> when(status.firebase) {
            FirebaseStage.UNAVAILABLE -> R.string.push_firebase_offline_fallback
            FirebaseStage.TOKEN_READY -> R.string.push_relay_offline_fallback
            else -> R.string.push_offline
        }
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
    fun resetSetup() { setup=false; ticketText=""; candidate=null; invalid=false; manual=false }
    fun runAction(block:suspend ()->Unit) {
        scope.launch {
            busy=true
            actionFailed=false
            try { block() }
            catch(e:CancellationException) { throw e }
            catch(_:Exception) { actionFailed=true }
            finally { busy=false }
        }
    }
    fun runRegistration(block:suspend ()->Unit) = runAction {
        enabling=true
        try { block() } finally { enabling=false }
    }
    val permission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        notificationsAllowed=notifications.areNotificationsEnabled()
        if(allowed) runRegistration { if(!relay.resume()) app.pushPairing.request() }
    }
    fun startSetup() {
        if(pairing.canRequest && (!status.enabled || status.stage==RelayStage.AUTH_FAILED) && !pairing.waiting) {
            if(android.os.Build.VERSION.SDK_INT>=33 && !notificationsAllowed &&
                androidx.core.content.ContextCompat.checkSelfPermission(context,android.Manifest.permission.POST_NOTIFICATIONS)!=
                android.content.pm.PackageManager.PERMISSION_GRANTED) permission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            else runRegistration { if(!relay.resume()) app.pushPairing.request() }
        }
        else runRegistration { if(!relay.resume()) setup=true }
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
            runRegistration { relay.enable(ticket) }
        } else if(ticket!=null) {
            standard=false
        }
    }
    Text(stringResource(R.string.push_title),style=MaterialTheme.typography.titleLarge)
    Text(stringResource(R.string.push_description),style=MaterialTheme.typography.bodyMedium)
    Text(stringResource(R.string.push_network_hint),style=MaterialTheme.typography.bodySmall,
        color=MaterialTheme.colorScheme.onSurfaceVariant)
    if(!relay.supported) {
        Text(stringResource(firebaseText),style=MaterialTheme.typography.bodyMedium)
        return
    }
    if(showSwitch) Row(verticalAlignment=Alignment.CenterVertically) {
        Text(stringResource(R.string.push_enable),Modifier.weight(1f))
        Switch(checked=status.enabled,onCheckedChange={ enabled ->
            if(enabled) startSetup() else runAction { relay.pause() }
        },enabled=!busy && !pairing.waiting)
    }
    Row(Modifier.fillMaxWidth().toggleable(settings.sharePushDeviceStatistics,enabled=!busy,role=Role.Checkbox,
        onValueChange={ enabled -> runAction { app.repository.sharePushDeviceStatistics(enabled) } }),
        verticalAlignment=Alignment.CenterVertically) {
        Checkbox(checked=settings.sharePushDeviceStatistics,onCheckedChange=null,enabled=!busy)
        Column(Modifier.padding(start=10.dp,top=6.dp,bottom=6.dp)) {
            Text(stringResource(R.string.push_share_device_statistics),style=MaterialTheme.typography.bodyMedium)
            Text(stringResource(R.string.push_share_device_statistics_hint),style=MaterialTheme.typography.bodySmall,
                color=MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    val registering=enabling || (status.enabled && status.stage==RelayStage.CONNECTING) || pairing.waiting
    if(showSwitch || status.enabled) {
        PushCheck(notificationsAllowed,if(notificationsAllowed) R.string.push_notifications_allowed else R.string.push_notifications_blocked)
    }
    AnimatedVisibility(registering || showSwitch || status.enabled,enter=expandVertically()+fadeIn(),exit=shrinkVertically()+fadeOut()) {
        AnimatedContent(registering,transitionSpec={fadeIn(tween(190)) togetherWith fadeOut(tween(160))},label="Push registration") { inProgress ->
            if(inProgress) Row(Modifier.fillMaxWidth().padding(vertical=4.dp),verticalAlignment=Alignment.CenterVertically,
                horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                CircularProgressIndicator(Modifier.size(18.dp),strokeWidth=2.dp)
                Text(stringResource(if(pairing.waiting && pairing.canCancel) R.string.push_pair_waiting else R.string.push_checking),
                    style=MaterialTheme.typography.bodyMedium)
            } else Column {
                PushCheck(status.enabled && status.stage==RelayStage.REGISTERED,
                    if(!status.enabled && status.fingerprint.isNotBlank()) R.string.push_paused_saved else stateText)
                if(status.enabled) PushCheck(status.receivedPush,
                    if(status.receivedPush) R.string.push_received else R.string.push_awaiting_first)
            }
        }
    }
    if(pairing.canCancel) FilledTonalButton(onClick={runAction { app.pushPairing.cancel() }},enabled=!busy) {
        Text(stringResource(R.string.ui_cancellation))
    }
    PushPairingReview(pairing,status.stage==RelayStage.REGISTERED,busy) { request,approved ->
        runAction { app.pushPairing.decide(request,approved) }
    }
    val pairingMessage=if(actionFailed) R.string.push_pair_error else when(pairing.notice) {
        PairingNotice.NONE -> null
        PairingNotice.EXPIRED -> R.string.push_pair_expired
        PairingNotice.DECLINED -> R.string.push_pair_declined
        PairingNotice.FAILED -> R.string.push_pair_error
    }
    pairingMessage?.let { Text(stringResource(it),color=MaterialTheme.colorScheme.error) }
    if(((!showSwitch && !status.enabled) || (status.enabled && status.stage==RelayStage.AUTH_FAILED)) && !pairing.waiting) {
        FilledTonalButton(onClick=::startSetup,enabled=!busy) {
            Text(stringResource(if(status.enabled) R.string.push_configure else R.string.push_enable))
        }
    }
    if(!compact) {
        Column {
            TextButton(onClick={details=!details}) {
                Text(stringResource(if(details) R.string.push_hide_advanced else R.string.push_show_advanced))
            }
            AnimatedVisibility(details,
                enter=expandVertically(tween(220),expandFrom=Alignment.Top)+fadeIn(tween(150)),
                exit=shrinkVertically(tween(220),shrinkTowards=Alignment.Top)+fadeOut(tween(140))) {
                Column(Modifier.padding(top=4.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.push_firebase_status,stringResource(firebaseText)),style=MaterialTheme.typography.bodyMedium)
                    if(status.fingerprint.isNotBlank()) Text(stringResource(R.string.push_fingerprint,status.fingerprint),
                        style=MaterialTheme.typography.bodySmall)
                    FilledTonalButton(onClick={setup=true},enabled=!busy) { Text(stringResource(R.string.push_configure)) }
                    if(status.fingerprint.isNotBlank()) {
                        FilledTonalButton(onClick={runAction { relay.check() }},enabled=!busy) { Text(stringResource(R.string.push_check)) }
                        FilledTonalButton(onClick={relay.scheduleMaintenance(force=true)},enabled=!busy) { Text(stringResource(R.string.push_register_again)) }
                        FilledTonalButton(onClick={runAction { relay.disable() }},enabled=!busy) { Text(stringResource(R.string.push_revoke)) }
                    }
                }
            }
        }
    }
    if(setup) MediaDialogWithAction(::resetSetup,blurBehind=false) { interactive,dismiss ->
        val shape=RoundedCornerShape(26.dp)
        Surface(Modifier.padding(20.dp).widthIn(max=450.dp).fillMaxWidth().popupBackdrop(shape),shape=shape,
            color=frostedTint(MaterialTheme.colorScheme.surfaceContainerHigh)) {
            Column(Modifier.imePadding().verticalScroll(rememberScrollState()).padding(18.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.push_configure),style=MaterialTheme.typography.titleLarge)
                val setupHint=when {
                    manual || !standardPairing -> R.string.push_setup_qr_hint
                    settings.diskPath.isBlank() -> R.string.push_pair_connect_disk
                    pairing.canRequest -> R.string.push_pair_standard_ready
                    else -> R.string.push_pair_contact_missing
                }
                Text(stringResource(setupHint),style=MaterialTheme.typography.bodyMedium)
                if(manual) Row(verticalAlignment=Alignment.CenterVertically) {
                    RadioButton(standard,{standard=true;candidate=null;invalid=false},enabled=relay.standard!=null && interactive)
                    Text(stringResource(R.string.push_standard))
                }
                if(manual) Row(verticalAlignment=Alignment.CenterVertically) {
                    RadioButton(!standard,{standard=false;candidate=null;invalid=false},enabled=interactive)
                    Text(stringResource(R.string.push_custom))
                }
                if(manual && relay.standard==null) Text(stringResource(R.string.push_no_standard),style=MaterialTheme.typography.bodySmall)
                FilledTonalButton(onClick={
                    candidate=null
                    invalid=false
                    scanner.launch(ScanOptions().setCaptureActivity(SubmarineQrActivity::class.java)
                        .setDesiredBarcodeFormats(ScanOptions.QR_CODE).setPrompt(scanPrompt)
                        .setBeepEnabled(false).setOrientationLocked(false))
                },enabled=interactive && !busy) { Text(scanPrompt) }
                if(!manual) TextButton(onClick={ manual=true },enabled=interactive) {
                    Text(stringResource(R.string.push_enter_ticket))
                }
                if(manual) OutlinedTextField(ticketText,{ticketText=it.take(16_384);candidate=null;invalid=false},Modifier.fillMaxWidth(),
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
                    if(manual || candidate!=null) Button(enabled=(candidate!=null || ticketText.isNotBlank()) && interactive,onClick={
                        if(ticket!=null) dismiss { runRegistration { relay.enable(ticket) } }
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

@Composable internal fun PushPairingScreen() {
    val app=LocalContext.current.applicationContext as SubmarineApp
    val pairing by app.pushPairing.state.collectAsStateWithLifecycle()
    val status by app.pushRelay.status.collectAsStateWithLifecycle()
    val scope=rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement=Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.push_pair_review),style=MaterialTheme.typography.headlineSmall)
        if(pairing.queued==0 && pairing.relayQueued==0 && !pairing.operatorBusy) {
            Text(stringResource(R.string.push_pair_empty))
        }
        PushPairingReview(pairing,status.stage==RelayStage.REGISTERED,busy) { request,approved ->
            busy=true
            failed=false
            scope.launch {
                try { app.pushPairing.decide(request,approved) }
                catch(e:CancellationException) { throw e }
                catch(_:Exception) { failed=true }
                finally { busy=false }
            }
        }
        if(failed) Text(stringResource(R.string.push_pair_error),color=MaterialTheme.colorScheme.error)
    }
}

@Composable private fun PushPairingReview(pairing:PairingState,registered:Boolean,busy:Boolean,
    decide:(String,Boolean)->Unit) {
    if(pairing.relayQueued>0) {
        Text(stringResource(R.string.push_pair_relay_queue,pairing.relayQueued),style=MaterialTheme.typography.bodyMedium)
        Text(stringResource(R.string.push_pair_relay_admin),style=MaterialTheme.typography.bodySmall)
    }
    if(pairing.queued>0) Text(stringResource(R.string.push_pair_queue,pairing.queued),style=MaterialTheme.typography.bodyMedium)
    if(pairing.operatorBusy) Text(stringResource(R.string.push_pair_sending),style=MaterialTheme.typography.bodyMedium)
    else if(pairing.incomingName.isNotEmpty()) {
        Text(stringResource(R.string.push_pair_from,pairing.incomingName),style=MaterialTheme.typography.bodyMedium)
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(onClick={decide(pairing.requestId,true)},enabled=!busy && registered) {
                Text(stringResource(R.string.push_pair_approve))
            }
            TextButton(onClick={decide(pairing.requestId,false)},enabled=!busy) {
                Text(stringResource(R.string.push_pair_decline))
            }
        }
    }
}

@Composable private fun PushCheck(done:Boolean,label:Int) {
    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(9.dp)) {
        val tint=if(done) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
        Icon(if(done) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked,null,Modifier.size(19.dp),tint=tint)
        Text(stringResource(label),style=MaterialTheme.typography.bodyMedium)
    }
}
