package app.submarine.firebaseadmin

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

@Composable private fun FcmCount(label:String) {
    val palette=MaterialTheme.colorScheme
    Surface(shape=RoundedCornerShape(50),color=palette.surfaceVariant,contentColor=palette.onSurfaceVariant) {
        Text(label,Modifier.padding(horizontal=10.dp,vertical=5.dp),style=MaterialTheme.typography.labelMedium,maxLines=1,softWrap=false)
    }
}

@Composable private fun AdminButton(
    label:String,onClick:()->Unit,enabled:Boolean=true,colors:ButtonColors=ButtonDefaults.filledTonalButtonColors(),
    expanded:Boolean?=null
) {
    val interaction=remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if(pressed) .94f else 1f,tween(if(pressed) 90 else 160),label="Admin button press")
    Button(onClick=onClick,enabled=enabled,colors=colors,interactionSource=interaction,
        contentPadding=PaddingValues(horizontal=14.dp,vertical=7.dp),modifier=Modifier.graphicsLayer {
            scaleX=scale; scaleY=scale
        }) {
        Text(label,style=MaterialTheme.typography.labelLarge)
        if(expanded!=null) {
            val rotation by animateFloatAsState(if(expanded) 180f else 0f,tween(220),label="Device actions chevron")
            val ink=LocalContentColor.current
            Canvas(Modifier.padding(start=5.dp).size(12.dp).graphicsLayer { rotationZ=rotation }) {
                val left=Offset(size.width*.15f,size.height*.37f)
                val right=Offset(size.width*.85f,left.y)
                val tip=Offset(center.x,size.height*.68f)
                drawLine(ink,left,tip,1.5.dp.toPx(),StrokeCap.Round)
                drawLine(ink,tip,right,1.5.dp.toPx(),StrokeCap.Round)
            }
        }
    }
}

private data class DeviceNote(val name:String="",val model:String="",val android:String="") {
    val title:String get()=name.ifBlank { model }
}
private data class RouterAction(val target:RelayConnection,val installKey:Boolean)

@Composable private fun adminInputColors():TextFieldColors {
    val palette=MaterialTheme.colorScheme
    return TextFieldDefaults.colors(focusedContainerColor=palette.secondaryContainer.copy(alpha=.45f),
        unfocusedContainerColor=palette.surfaceVariant.copy(alpha=.68f),focusedIndicatorColor=Color.Transparent,
        unfocusedIndicatorColor=Color.Transparent,disabledIndicatorColor=Color.Transparent)
}

class MainActivity:ComponentActivity() {
    @OptIn(ExperimentalLayoutApi::class)
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val relay=RelaySsh(applicationContext)
        val preferences=getSharedPreferences("admin",MODE_PRIVATE)
        setContent {
            val colors=if(isSystemInDarkTheme()) darkColorScheme(primary=Color(0xFF8EE2CE),
                surface=Color(0xFF0B1720),surfaceContainer=Color(0xFF14232E))
                else lightColorScheme(primary=Color(0xFF086859),surface=Color(0xFFF5F7F6),surfaceContainer=Color.White)
            MaterialTheme(colorScheme=colors) {
                var host by rememberSaveable { mutableStateOf(preferences.getString("host","192.168.24.1").orEmpty()) }
                var port by rememberSaveable { mutableStateOf(preferences.getString("port","22").orEmpty()) }
                var username by rememberSaveable { mutableStateOf(preferences.getString("ssh-username","root").orEmpty()) }
                var fingerprint by rememberSaveable { mutableStateOf(preferences.getString("fingerprint","").orEmpty()) }
                val connection=RelayConnection(host.trim(),port.toIntOrNull() ?: 0,normalizeRelayFingerprint(fingerprint).orEmpty(),username.trim())
                var discovered by remember { mutableStateOf<RouterAction?>(null) }
                var passwordAction by remember { mutableStateOf<RouterAction?>(null) }
                var dropbearReply by remember(host,port,username) { mutableStateOf<DropbearReply?>(null) }
                var keyInstallFeedback by remember(host,port,username) { mutableIntStateOf(0) }
                var snapshot by remember(connection) { mutableStateOf<RelayStatus?>(null) }
                var selectedRequests by remember(connection) { mutableStateOf(emptySet<String>()) }
                var confirmingRequests by remember(connection) { mutableStateOf(emptyList<String>()) }
                var error by remember(connection) { mutableIntStateOf(0) }
                var busy by remember { mutableStateOf(false) }
                var publicKey by remember { mutableStateOf<String?>(null) }
                var revoking by remember { mutableStateOf<Device?>(null) }
                var testFeedback by remember(connection) { mutableStateOf<Pair<String,Int>?>(null) }
                var naming by remember { mutableStateOf<Device?>(null) }
                var managingProfiles by rememberSaveable { mutableStateOf(false) }
                var profileFingerprint by rememberSaveable { mutableStateOf("") }
                var deviceQuery by rememberSaveable { mutableStateOf("") }
                var configuring by rememberSaveable { mutableStateOf(true) }
                var unblocking by remember { mutableStateOf<EnrollmentProfile?>(null) }
                val labels=remember { mutableStateMapOf<String,DeviceNote>() }
                val scope=rememberCoroutineScope()
                val clipboard=LocalClipboardManager.current
                val focusManager=LocalFocusManager.current
                fun labelKey(device:Device)="label/${connection.fingerprint}/${device.id}"
                fun note(device:Device):DeviceNote {
                    val key=labelKey(device)
                    return labels[key] ?: DeviceNote(preferences.getString(key,"").orEmpty(),
                        preferences.getString("$key/model","").orEmpty(),preferences.getString("$key/android","").orEmpty())
                }
                fun operation(block:suspend ()->Unit) {
                    if(busy) return
                    busy=true
                    error=0
                    scope.launch {
                        try { block() }
                        catch(e:CancellationException) { throw e }
                        catch(_:RelayHostKeyMismatch) { error=R.string.relay_wrong_fingerprint }
                        catch(_:RelayKeyNotAuthorized) { error=R.string.relay_key_not_authorized }
                        catch(_:RelayUnreachable) { error=R.string.relay_unreachable }
                        catch(_:RelayDropbearUnavailable) { error=R.string.relay_dropbear_denied }
                        catch(_:RelayPasswordRejected) { error=R.string.relay_password_rejected }
                        catch(_:RelayKeyInstallFailed) { error=R.string.relay_key_install_failed }
                        catch(_:RelayKeyInstallConflict) { error=R.string.relay_key_install_conflict }
                        catch(_:Exception) { error=R.string.operation_failed }
                        finally { busy=false }
                    }
                }
                fun saveConnection(target:RelayConnection) {
                    preferences.edit().putString("host",target.host).putString("port",target.port.toString())
                        .putString("ssh-username",target.username).putString("fingerprint",target.fingerprint).apply()
                }
                suspend fun readDropbear(target:RelayConnection,password:ByteArray?=null) {
                    val reply=try {
                        withContext(Dispatchers.IO) { relay.readDropbearFingerprint(target,password) }
                    } catch(e:RelayKeyNotAuthorized) {
                        passwordAction=RouterAction(target,false)
                        return
                    } catch(e:RelayDropbearUnavailable) {
                        if(password!=null) throw e
                        passwordAction=RouterAction(target,false)
                        return
                    } finally { password?.fill(0) }
                    fingerprint=reply.fingerprint
                    dropbearReply=reply
                    saveConnection(target)
                    clipboard.setText(AnnotatedString(reply.fingerprint))
                }
                suspend fun continueRouterAction(action:RouterAction) {
                    if(action.installKey) passwordAction=action else readDropbear(action.target)
                }
                fun startRouterAction(installKey:Boolean) {
                    if(!connection.endpointValid) { error=R.string.relay_invalid_endpoint; return }
                    focusManager.clearFocus()
                    dropbearReply=null
                    keyInstallFeedback=0
                    operation {
                        if(connection.fingerprint.isEmpty()) {
                            val pin=withContext(Dispatchers.IO) { relay.discoverFingerprint(connection) }
                            discovered=RouterAction(connection.copy(fingerprint=pin),installKey)
                        } else continueRouterAction(RouterAction(connection,installKey))
                    }
                }
                suspend fun installKey(target:RelayConnection,password:ByteArray) {
                    val added=try {
                        withContext(Dispatchers.IO) { relay.installManagementKey(target,password) }
                    } finally { password.fill(0) }
                    keyInstallFeedback=if(added) R.string.relay_key_added else R.string.relay_key_already_present
                    saveConnection(target)
                    snapshot=withContext(Dispatchers.IO) { relay.status(target) }
                    configuring=false
                }
                fun refresh() {
                    if(!connection.valid) { error=R.string.relay_invalid_connection; return }
                    operation {
                        val result=withContext(Dispatchers.IO) { relay.status(connection) }
                        saveConnection(connection)
                        snapshot=result
                        configuring=false
                    }
                }
                fun sendDeviceRequest(device:Device,info:Boolean) {
                    testFeedback=null
                    operation {
                        val result=withContext(Dispatchers.IO) {
                            if(info) relay.requestDeviceInfo(connection,device.id) else relay.testPush(connection,device.id)
                        }
                        testFeedback=device.id to when(result) {
                            "accepted" -> if(info) R.string.device_info_requested else R.string.test_push_accepted
                            "limited","quota" -> R.string.test_push_limited
                            "inactive","unregistered" -> R.string.test_push_inactive
                            else -> if(info) R.string.device_info_failed else R.string.test_push_failed
                        }
                        if(result=="unregistered") snapshot=withContext(Dispatchers.IO) { relay.status(connection) }
                    }
                }
                fun profilePermission(profile:String,allowed:Boolean)=operation {
                    snapshot=withContext(Dispatchers.IO) {
                        relay.setEnrollmentPermission(connection,profile,allowed)
                        relay.status(connection)
                    }
                }
                val palette=MaterialTheme.colorScheme
                val dangerButton=ButtonDefaults.buttonColors(containerColor=palette.error,contentColor=palette.onError)
                val scroll=rememberScrollState()
                Surface(Modifier.fillMaxSize(),color=palette.surface) {
                    Column(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(
                        palette.primaryContainer.copy(alpha=.65f),palette.surface,palette.surface)))
                        .safeDrawingPadding().imePadding().adminScrollEdges(scroll).verticalScroll(scroll)
                        .padding(20.dp).fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                        Text("Firebase Admin",style=MaterialTheme.typography.headlineLarge,modifier=Modifier.padding(top=10.dp,bottom=3.dp))
                        AdminCard {
                        Column {
                        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.relay_connection),style=MaterialTheme.typography.titleMedium)
                                AnimatedVisibility(snapshot!=null && !configuring) {
                                    Text(connection.host,style=MaterialTheme.typography.bodyMedium,color=palette.onSurfaceVariant)
                                }
                            }
                            if(snapshot!=null) {
                                IconButton(onClick=::refresh,enabled=!busy) {
                                    Icon(Icons.Default.Refresh,stringResource(R.string.refresh))
                                }
                                FilledTonalIconButton(onClick={configuring=!configuring},enabled=!busy) {
                                    Icon(if(configuring) Icons.Default.Close else Icons.Default.Settings,
                                        stringResource(if(configuring) R.string.hide_connection else R.string.edit_connection))
                                }
                            }
                        }
                        AnimatedVisibility(configuring || snapshot==null,
                            enter=expandVertically(tween(220),expandFrom=Alignment.Top)+fadeIn(tween(170)),
                            exit=shrinkVertically(tween(220),shrinkTowards=Alignment.Top)+fadeOut(tween(145))) {
                        Column(Modifier.padding(top=8.dp),verticalArrangement=Arrangement.spacedBy(9.dp)) {
                        OutlinedTextField(host,{host=it},Modifier.fillMaxWidth(),enabled=!busy,singleLine=true,
                            shape=RoundedCornerShape(18.dp),label={Text(stringResource(R.string.relay_host))})
                        OutlinedTextField(port,{port=it},Modifier.fillMaxWidth(),enabled=!busy,singleLine=true,
                            shape=RoundedCornerShape(18.dp),
                            keyboardOptions=androidx.compose.foundation.text.KeyboardOptions(keyboardType=androidx.compose.ui.text.input.KeyboardType.Number),
                            label={Text(stringResource(R.string.ssh_port))})
                        OutlinedTextField(username,{username=it.take(64)},Modifier.fillMaxWidth(),enabled=!busy,singleLine=true,
                            shape=RoundedCornerShape(18.dp),label={Text(stringResource(R.string.relay_ssh_username))})
                        OutlinedTextField(fingerprint,{fingerprint=normalizeRelayFingerprint(it) ?: it.take(512)},Modifier.fillMaxWidth(),
                            enabled=!busy,singleLine=true,shape=RoundedCornerShape(18.dp),
                            label={Text(stringResource(R.string.host_fingerprint))},
                            supportingText={Text(stringResource(R.string.relay_fingerprint_hint))})
                        FlowRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp,Alignment.CenterHorizontally),
                            verticalArrangement=Arrangement.spacedBy(4.dp)) {
                            if(snapshot==null) AdminButton(stringResource(R.string.connect),
                                ::refresh,enabled=!busy,colors=ButtonDefaults.buttonColors())
                            AdminButton(stringResource(R.string.relay_read_dropbear),{startRouterAction(false)},enabled=!busy)
                            AdminButton(stringResource(R.string.relay_install_key_auto),{startRouterAction(true)},enabled=!busy)
                            AdminButton(stringResource(R.string.admin_key),enabled=!busy,onClick={
                                operation { publicKey=withContext(Dispatchers.IO) { relay.authorizedKey() } }
                            })
                        }
                        dropbearReply?.let { reply ->
                            Text(stringResource(R.string.relay_dropbear_success),style=MaterialTheme.typography.labelLarge)
                            SelectionContainer {
                                Text(reply.output,style=MaterialTheme.typography.bodySmall,fontFamily=FontFamily.Monospace)
                            }
                            AdminButton(stringResource(R.string.relay_copy_output),
                                onClick={clipboard.setText(AnnotatedString(reply.output))})
                        }
                        }
                        }
                        AnimatedVisibility(busy) { LinearProgressIndicator(Modifier.fillMaxWidth().padding(top=8.dp)) }
                        if(keyInstallFeedback!=0) Text(stringResource(keyInstallFeedback),Modifier.padding(top=8.dp),
                            color=palette.primary,style=MaterialTheme.typography.bodyMedium)
                        }
                        }
                        var visibleError by remember { mutableIntStateOf(0) }
                        SideEffect { if(error!=0) visibleError=error }
                        AnimatedVisibility(error!=0 && visibleError!=0) {
                            Surface(shape=RoundedCornerShape(22.dp),color=palette.errorContainer,contentColor=palette.onErrorContainer) {
                                Text(stringResource(visibleError),Modifier.padding(14.dp))
                            }
                        }
                        snapshot?.let { status ->
                            AdminCard {
                            Text(stringResource(if(status.operatorConfigured) R.string.phone_approval else R.string.ticket_approval),
                                style=MaterialTheme.typography.labelLarge)
                            status.enrollmentMode?.let { mode ->
                                Text(stringResource(R.string.enrollment_policy),style=MaterialTheme.typography.titleMedium)
                                FlowRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp,Alignment.CenterHorizontally)) {
                                    for((option,label) in listOf("manual" to R.string.enrollment_manual,
                                        "automatic" to R.string.enrollment_automatic,"first-time" to R.string.enrollment_first_time)) {
                                        val selected=mode==option
                                        FilterChip(selected=selected,enabled=!busy,onClick={
                                            if(!selected) operation {
                                                snapshot=withContext(Dispatchers.IO) {
                                                    relay.setEnrollmentMode(connection,option)
                                                    relay.status(connection)
                                                }
                                            }
                                        },label={Text(stringResource(label))})
                                    }
                                }
                                AnimatedContent(mode,transitionSpec={fadeIn() togetherWith fadeOut()},label="Enrollment mode") { value ->
                                    Text(stringResource(when(value) {
                                        "automatic" -> R.string.enrollment_automatic_hint
                                        "first-time" -> R.string.enrollment_first_time_hint
                                        else -> R.string.enrollment_manual_hint
                                    }),style=MaterialTheme.typography.bodySmall)
                                }
                            }
                            }
                            val pending=status.requests.filter { it.decision=="pending" }
                            val canBatch=status.batchApproval && pending.size>1
                            val selection=pending.map { it.nonce }.filter { it in selectedRequests }
                            LaunchedEffect(pending) {
                                selectedRequests=selectedRequests.intersect(pending.map { it.nonce }.toSet())
                            }
                            if(pending.isNotEmpty()) {
                                Text(stringResource(R.string.pending_requests_count,pending.size),
                                    style=MaterialTheme.typography.titleMedium)
                                if(canBatch) {
                                    FlowRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp,Alignment.CenterHorizontally)) {
                                        val allSelected=selection.size==pending.size
                                        AdminButton(stringResource(if(allSelected) R.string.clear_requests else R.string.select_requests),
                                            enabled=!busy,onClick={
                                                selectedRequests=if(allSelected) emptySet() else pending.map { it.nonce }.toSet()
                                            })
                                        AnimatedVisibility(selection.size>1) {
                                            AdminButton(stringResource(R.string.approve_selected_requests,selection.size),
                                                enabled=!busy,onClick={confirmingRequests=selection})
                                        }
                                    }
                                }
                            }
                            for(request in pending) {
                                AdminCard {
                                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text(request.label.ifBlank { request.profile.take(16) })
                                            if(request.label.isNotBlank()) Text(request.profile.take(16),style=MaterialTheme.typography.labelSmall)
                                        }
                                        if(canBatch) {
                                            Checkbox(checked=request.nonce in selectedRequests,enabled=!busy,onCheckedChange={ checked ->
                                                selectedRequests=if(checked) selectedRequests+request.nonce else selectedRequests-request.nonce
                                            })
                                        }
                                    }
                                        Text(stringResource(R.string.valid_until,DateFormat.getDateTimeInstance(
                                            DateFormat.SHORT,DateFormat.SHORT).format(Date(request.expires))))
                                        FlowRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp,Alignment.CenterHorizontally)) {
                                            for(approve in listOf(true,false)) {
                                                    FilledTonalButton(enabled=!busy,onClick={
                                                    operation {
                                                        snapshot=withContext(Dispatchers.IO) {
                                                            relay.decide(connection,request.nonce,approve)
                                                            relay.status(connection)
                                                        }
                                                    }
                                                }) { Text(stringResource(if(approve) R.string.approve_request else R.string.reject_request)) }
                                            }
                                            if(status.profiles!=null && status.profiles.none { it.id==request.profile && (it.allowed || it.blocked) }) {
                                                TextButton(enabled=!busy,onClick={profilePermission(request.profile,true)}) {
                                                    Text(stringResource(R.string.grant_enrollment))
                                                }
                                            }
                                        }
                                }
                            }
                            val search=remember(deviceQuery) { deviceQuery.trim().split(Regex("\\s+")).filter(String::isNotEmpty) }
                            val labels=status.profiles.orEmpty().associate { it.id to it.label }
                            val matchingDevices=status.devices.filter { device ->
                                val local=note(device)
                                matchesDeviceQuery(search,local.name,local.model,device.name,device.model,device.profile,device.id,labels[device.profile].orEmpty())
                            }
                            val matchingProfileIds=matchingDevices.mapTo(hashSetOf()) { it.profile }
                            TextField(deviceQuery,{deviceQuery=it.take(128)},Modifier.fillMaxWidth(),singleLine=true,
                                shape=RoundedCornerShape(24.dp),colors=adminInputColors(),
                                placeholder={Text(stringResource(R.string.device_search))},
                                leadingIcon={Icon(Icons.Default.Search,null)},
                                trailingIcon=if(deviceQuery.isNotBlank()) {{
                                    IconButton(onClick={deviceQuery=""}) { Icon(Icons.Default.Close,stringResource(R.string.clear_search)) }
                                }} else null)
                            status.profiles?.let { profiles ->
                                Column(Modifier.fillMaxWidth(),horizontalAlignment=Alignment.CenterHorizontally) {
                                AdminButton(stringResource(R.string.enrollment_permissions),{
                                    if(managingProfiles) focusManager.clearFocus()
                                    managingProfiles=!managingProfiles
                                },
                                    expanded=managingProfiles)
                                AnimatedVisibility(managingProfiles,
                                    enter=expandVertically(tween(220),expandFrom=Alignment.Top)+fadeIn(tween(170)),
                                    exit=shrinkVertically(tween(220),shrinkTowards=Alignment.Top)+fadeOut(tween(145))) {
                                    Column(Modifier.fillMaxWidth().padding(top=9.dp),
                                        verticalArrangement=Arrangement.spacedBy(9.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                                    TextField(profileFingerprint,{profileFingerprint=it.trim().take(64)},
                                        Modifier.fillMaxWidth(),enabled=!busy,singleLine=true,
                                        shape=RoundedCornerShape(24.dp),colors=adminInputColors(),
                                        label={Text(stringResource(R.string.profile_fingerprint))})
                                    AdminButton(stringResource(R.string.grant_enrollment),{profilePermission(profileFingerprint.lowercase(),true)},
                                        enabled=!busy && profileFingerprint.matches(Regex("[a-fA-F0-9]{64}")))
                                    val matchingProfiles=profiles.filter { it.id in matchingProfileIds || matchesDeviceQuery(search,it.id,it.label) }
                                    if(matchingProfiles.isEmpty() && search.isNotEmpty())
                                        Text(stringResource(R.string.device_search_empty),style=MaterialTheme.typography.bodySmall)
                                    for(profile in matchingProfiles) key(profile.id) {
                                        Card(shape=RoundedCornerShape(24.dp)) {
                                            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                                                val devices=status.devices.filter { it.profile==profile.id }
                                                val titles=devices.map { device ->
                                                    val local=note(device)
                                                    local.copy(name=local.name.ifBlank { device.name },model=local.model.ifBlank { device.model }).title
                                                }.filter { it.isNotBlank() }.distinct()
                                                Text(titles.joinToString(" · ").ifBlank { profile.label.ifBlank { profile.id.take(16) } },style=MaterialTheme.typography.titleMedium)
                                                if(titles.isNotEmpty() || profile.label.isNotBlank()) Text(profile.id.take(16),style=MaterialTheme.typography.labelSmall)
                                                if(devices.isEmpty()) Text(stringResource(R.string.device_registration_pending),style=MaterialTheme.typography.bodySmall)
                                                for(device in devices) {
                                                    val local=note(device)
                                                    val title=local.copy(name=local.name.ifBlank { device.name },model=local.model.ifBlank { device.model }).title
                                                    Text(title.ifBlank { device.id.take(12) },style=MaterialTheme.typography.bodyMedium)
                                                    if(status.testPush && device.status=="registered") {
                                                        AdminButton(stringResource(R.string.test_push_send),{sendDeviceRequest(device,false)},enabled=!busy)
                                                    }
                                                    if(title.isBlank() && status.requestDeviceInfo && device.status=="registered" && device.platform=="android") {
                                                        AdminButton(stringResource(R.string.device_info_request),{sendDeviceRequest(device,true)},enabled=!busy)
                                                    }
                                                }
                                                val label=when {
                                                    profile.blocked -> R.string.enrollment_blocked
                                                    profile.allowed -> R.string.enrollment_allowed
                                                    profile.withdrawn -> R.string.enrollment_withdrawn
                                                    else -> R.string.enrollment_manual
                                                }
                                                Text(stringResource(label))
                                                Box(Modifier.fillMaxWidth(),contentAlignment=Alignment.Center) {
                                                AdminButton(stringResource(when {
                                                    profile.blocked -> R.string.enrollment_unblock
                                                    profile.allowed -> R.string.withdraw_enrollment
                                                    else -> R.string.grant_enrollment
                                                }),enabled=!busy,onClick={
                                                    if(profile.blocked) unblocking=profile
                                                    else profilePermission(profile.id,!profile.allowed)
                                                })
                                                }
                                            }
                                        }
                                    }
                                    }
                                }
                                }
                            }
                            Text(stringResource(R.string.devices_section),style=MaterialTheme.typography.titleLarge,
                                modifier=Modifier.padding(top=6.dp))
                            if(matchingDevices.isEmpty()) Text(stringResource(if(search.isEmpty()) R.string.no_devices else R.string.device_search_empty))
                            for(device in matchingDevices) {
                                key(device.id) {
                                    var actionsExpanded by rememberSaveable { mutableStateOf(false) }
                                    AdminCard(compact=true) {
                                            val local=note(device)
                                            val details=local.copy(name=local.name.ifBlank { device.name.ifBlank { labels[device.profile].orEmpty() } },model=local.model.ifBlank { device.model })
                                            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp),
                                                verticalAlignment=Alignment.CenterVertically) {
                                                Text(details.title.ifBlank { device.id.take(12) },Modifier.weight(1f),
                                                    style=MaterialTheme.typography.titleMedium,maxLines=2,overflow=TextOverflow.Ellipsis)
                                                AnimatedContent(device.status,transitionSpec={fadeIn() togetherWith fadeOut()},label="Device status") { value ->
                                                    val statusLabel=when(value) {
                                                        "registered" -> R.string.registered
                                                        "pending" -> R.string.pending
                                                        else -> R.string.device_inactive
                                                    }
                                                    Surface(shape=RoundedCornerShape(50),
                                                        color=if(value=="registered") palette.primaryContainer else palette.surfaceVariant,
                                                        contentColor=if(value=="registered") palette.onPrimaryContainer else palette.onSurfaceVariant) {
                                                        Text(stringResource(statusLabel),Modifier.padding(horizontal=9.dp,vertical=4.dp),
                                                            style=MaterialTheme.typography.labelSmall)
                                                    }
                                                }
                                            }
                                            val metadata=listOfNotNull(when(device.platform) { "ios" -> "iOS"; "web" -> "iOS · Web Push"; else -> null },
                                                details.model.takeIf { it.isNotBlank() && it!=details.title },
                                                details.android.takeIf { it.isNotBlank() && device.platform=="android" }?.let { stringResource(R.string.android_version_value,it) },
                                                device.id.take(12).takeIf { details.title.isNotBlank() })
                                            if(metadata.isNotEmpty()) Text(metadata.joinToString(" · "),color=palette.onSurfaceVariant,
                                                style=MaterialTheme.typography.bodySmall)
                                            if(device.until>0) Text(stringResource(R.string.valid_until,
                                                DateFormat.getDateTimeInstance(DateFormat.SHORT,DateFormat.SHORT).format(Date(device.until))),
                                                style=MaterialTheme.typography.bodySmall,color=palette.onSurfaceVariant)
                                            Text(stringResource(R.string.accepted_counts),style=MaterialTheme.typography.labelMedium,
                                                color=palette.onSurfaceVariant)
                                            FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp),
                                                verticalArrangement=Arrangement.spacedBy(4.dp)) {
                                                FcmCount(stringResource(R.string.accepted_wake_count,device.wake))
                                                FcmCount(stringResource(R.string.accepted_call_count,device.call))
                                            }
                                            Column(Modifier.fillMaxWidth()) {
                                            FlowRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp,Alignment.CenterHorizontally)) {
                                                if(status.testPush && device.status=="registered") {
                                                    AdminButton(stringResource(R.string.test_push_send),{sendDeviceRequest(device,false)},
                                                        enabled=!busy,colors=ButtonDefaults.buttonColors())
                                                }
                                                AdminButton(stringResource(if(actionsExpanded) R.string.device_actions_hide else R.string.device_actions),
                                                    {actionsExpanded=!actionsExpanded},expanded=actionsExpanded)
                                            }
                                            AnimatedVisibility(actionsExpanded,
                                                enter=expandVertically(tween(220),expandFrom=Alignment.Top)+fadeIn(tween(170)),
                                                exit=shrinkVertically(tween(220),shrinkTowards=Alignment.Top)+fadeOut(tween(145))) {
                                                Column(Modifier.fillMaxWidth().padding(top=3.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                                                    if(device.status=="registered") Text(stringResource(R.string.lease_renews),
                                                        style=MaterialTheme.typography.bodySmall,color=palette.onSurfaceVariant)
                                                    FlowRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp,Alignment.CenterHorizontally)) {
                                                        if(status.requestDeviceInfo && device.status=="registered" && device.platform=="android") {
                                                            AdminButton(stringResource(R.string.device_info_request),{sendDeviceRequest(device,true)},enabled=!busy)
                                                        }
                                                        AdminButton(stringResource(R.string.rename),{naming=device},enabled=!busy)
                                                        if(device.status!="expired") AdminButton(stringResource(R.string.revoke),{revoking=device},
                                                            enabled=!busy,colors=dangerButton)
                                                    }
                                                }
                                            }
                                            }
                                            testFeedback?.takeIf { it.first==device.id }?.let {
                                                Text(stringResource(it.second),style=MaterialTheme.typography.bodySmall)
                                            }
                                    }
                                }
                            }
                        }
                    }
                }
                if(confirmingRequests.isNotEmpty()) {
                    AlertDialog(onDismissRequest={confirmingRequests=emptyList()},shape=RoundedCornerShape(30.dp),
                        title={Text(stringResource(R.string.approve_selected_requests,confirmingRequests.size))},
                        text={Text(stringResource(R.string.approve_selected_hint))},
                        confirmButton={AdminButton(stringResource(R.string.approve_request),enabled=!busy,onClick={
                            val batch=confirmingRequests
                            confirmingRequests=emptyList()
                            operation {
                                withContext(Dispatchers.IO) { relay.approveBatch(connection,batch) }
                                selectedRequests=emptySet()
                                snapshot=withContext(Dispatchers.IO) { relay.status(connection) }
                            }
                        })},
                        dismissButton={TextButton(onClick={confirmingRequests=emptyList()}) { Text(stringResource(android.R.string.cancel)) }})
                }
                discovered?.let { action ->
                    val target=action.target
                    AlertDialog(onDismissRequest={discovered=null},shape=RoundedCornerShape(30.dp),
                        title={Text(stringResource(R.string.relay_confirm_host))},
                        text={
                            Column(verticalArrangement=Arrangement.spacedBy(10.dp)) {
                                Text(stringResource(R.string.relay_verify_host_hint,target.host,target.port))
                                SelectionContainer { Text(target.fingerprint,fontFamily=FontFamily.Monospace) }
                            }
                        },
                        confirmButton={Button(onClick={
                            discovered=null
                            fingerprint=target.fingerprint
                            saveConnection(target)
                            operation { continueRouterAction(action) }
                        }) { Text(stringResource(R.string.relay_host_verified)) }},
                        dismissButton={TextButton(onClick={discovered=null}) { Text(stringResource(android.R.string.cancel)) }})
                }
                passwordAction?.let { action ->
                    val target=action.target
                    var password by remember(action) { mutableStateOf("") }
                    AlertDialog(onDismissRequest={passwordAction=null},shape=RoundedCornerShape(30.dp),
                        title={Text(stringResource(R.string.relay_ssh_password))},
                        text={
                            Column(verticalArrangement=Arrangement.spacedBy(10.dp)) {
                                Text(stringResource(if(action.installKey) R.string.relay_install_key_hint else R.string.relay_password_hint,
                                    target.username,target.host))
                                OutlinedTextField(password,{password=it.take(256)},Modifier.fillMaxWidth(),singleLine=true,
                                    shape=RoundedCornerShape(18.dp),visualTransformation=PasswordVisualTransformation(),
                                    label={Text(stringResource(R.string.relay_ssh_password))},
                                    keyboardOptions=androidx.compose.foundation.text.KeyboardOptions(
                                        keyboardType=androidx.compose.ui.text.input.KeyboardType.Password))
                            }
                        },
                        confirmButton={Button(enabled=password.isNotEmpty() && !busy,onClick={
                            val bytes=password.toByteArray()
                            password=""
                            passwordAction=null
                            operation {
                                if(action.installKey) installKey(target,bytes) else readDropbear(target,bytes)
                            }
                        }) { Text(stringResource(if(action.installKey) R.string.relay_install_key_auto else R.string.relay_run_dropbear)) }},
                        dismissButton={TextButton(onClick={passwordAction=null}) { Text(stringResource(android.R.string.cancel)) }})
                }
                publicKey?.let { key ->
                    AlertDialog(onDismissRequest={publicKey=null},shape=RoundedCornerShape(30.dp),title={Text(stringResource(R.string.admin_key))},
                        text={Column(Modifier.heightIn(max=300.dp).verticalScroll(rememberScrollState()),
                            verticalArrangement=Arrangement.spacedBy(12.dp)) {
                            Text(stringResource(R.string.install_key))
                            Surface(shape=RoundedCornerShape(16.dp),color=palette.surfaceVariant) {
                                SelectionContainer {
                                    Text(key,Modifier.fillMaxWidth().padding(12.dp),fontFamily=FontFamily.Monospace,
                                        style=MaterialTheme.typography.bodySmall)
                                }
                            }
                        }},confirmButton={Button(onClick={
                            clipboard.setText(AnnotatedString(key));publicKey=null
                        }) { Text(stringResource(R.string.copy)) }},
                        dismissButton={FilledTonalButton(onClick={publicKey=null}) { Text(stringResource(android.R.string.cancel)) }})
                }
                revoking?.let { device ->
                    var remaining by remember(device.id) { mutableIntStateOf(3) }
                    LaunchedEffect(device.id) { repeat(3) { delay(1000); remaining-- } }
                    AlertDialog(onDismissRequest={revoking=null},shape=RoundedCornerShape(30.dp),title={Text(stringResource(R.string.revoke))},
                        text={Text(stringResource(R.string.revoke_prompt,note(device).title.ifBlank {
                            device.name.ifBlank { device.model.ifBlank { device.id.take(12) } }
                        }))},
                        confirmButton={Button(enabled=remaining==0 && !busy,colors=dangerButton,onClick={
                            revoking=null
                            operation {
                                withContext(Dispatchers.IO) { relay.revoke(connection,device.id) }
                                snapshot=withContext(Dispatchers.IO) { relay.status(connection) }
                            }
                        }) { Text(if(remaining>0) stringResource(R.string.revoke_countdown,remaining) else stringResource(R.string.revoke)) }},
                        dismissButton={FilledTonalButton(onClick={revoking=null}) { Text(stringResource(android.R.string.cancel)) }})
                }
                unblocking?.let { profile ->
                    AlertDialog(onDismissRequest={unblocking=null},title={Text(stringResource(R.string.enrollment_unblock))},
                        text={Text(stringResource(R.string.enrollment_unblock_hint,profile.id.take(16)))},
                        confirmButton={TextButton(onClick={
                            unblocking=null
                            operation {
                                snapshot=withContext(Dispatchers.IO) {
                                    relay.unblock(connection,profile.id)
                                    relay.status(connection)
                                }
                            }
                        }) { Text(stringResource(R.string.enrollment_unblock)) }},
                        dismissButton={TextButton(onClick={unblocking=null}) { Text(stringResource(android.R.string.cancel)) }})
                }
                naming?.let { device ->
                    var value by remember(device.id) { mutableStateOf(note(device)) }
                    AlertDialog(onDismissRequest={naming=null},title={Text(stringResource(R.string.rename))},shape=RoundedCornerShape(30.dp),
                        text={Column(Modifier.heightIn(max=340.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(9.dp)) {
                            OutlinedTextField(value.name,{value=value.copy(name=it.take(80))},Modifier.fillMaxWidth(),singleLine=true,
                                shape=RoundedCornerShape(16.dp),label={Text(stringResource(R.string.device_user_name))})
                            OutlinedTextField(value.model,{value=value.copy(model=it.take(64))},Modifier.fillMaxWidth(),singleLine=true,
                                shape=RoundedCornerShape(16.dp),label={Text(stringResource(R.string.device_model))})
                            OutlinedTextField(value.android,{value=value.copy(android=it.take(24))},Modifier.fillMaxWidth(),singleLine=true,
                                shape=RoundedCornerShape(16.dp),label={Text(stringResource(R.string.device_android_version))})
                            Text(stringResource(R.string.device_note_local),style=MaterialTheme.typography.bodySmall)
                        }},
                        confirmButton={TextButton(onClick={
                            val key=labelKey(device)
                            val saved=DeviceNote(value.name.trim(),value.model.trim(),value.android.trim())
                            labels[key]=saved
                            preferences.edit().putString(key,saved.name).putString("$key/model",saved.model)
                                .putString("$key/android",saved.android).apply()
                            naming=null
                        }) { Text(stringResource(R.string.save)) }},
                        dismissButton={TextButton(onClick={naming=null}) { Text(stringResource(android.R.string.cancel)) }})
                }
            }
        }
    }
}

@Composable private fun AdminCard(compact:Boolean=false,content:@Composable ColumnScope.()->Unit) {
    Surface(Modifier.fillMaxWidth(),shape=RoundedCornerShape(28.dp),
        color=MaterialTheme.colorScheme.surfaceContainer.copy(alpha=.93f),tonalElevation=1.dp) {
        Column(Modifier.fillMaxWidth().padding(if(compact) 14.dp else 16.dp),
            verticalArrangement=Arrangement.spacedBy(if(compact) 5.dp else 8.dp),content=content)
    }
}
