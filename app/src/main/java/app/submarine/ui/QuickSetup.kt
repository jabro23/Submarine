package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.net.Uri
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.submarine.MessageNotifications
import app.submarine.data.Repository
import kotlinx.coroutines.launch

@Composable fun QuickSetup(repo:Repository) {
    val context=LocalContext.current
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    var revision by remember { mutableIntStateOf(0) }
    val activity = LocalActivity.current
    var blocked by rememberSaveable { mutableStateOf(emptyArray<String>()) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        val unavailable = grants.filter { (permission, granted) ->
            !granted && activity?.shouldShowRequestPermissionRationale(permission) == false
        }.keys
        blocked = ((blocked.toSet() - grants.keys) + unavailable).toTypedArray()
        if (grants[Manifest.permission.POST_NOTIFICATIONS] == true) MessageNotifications.update(context, repo)
        revision++
    }
    val results = remember(revision) { permissionReport(context) }
    fun openSettings(result: PermissionResult) {
        runCatching { context.startActivity(result.settings) }
            .onFailure { context.startActivity(applicationDetails(context)) }
    }
    fun request(result: PermissionResult) {
        if (result.permissions.isEmpty()) openSettings(result)
        else launcher.launch(result.permissions.toTypedArray())
    }
    DisposableEffect(lifecycle) {
        val observer=LifecycleEventObserver { _,event -> if(event==Lifecycle.Event.ON_RESUME) revision++ }
        lifecycle.addObserver(observer); onDispose { lifecycle.removeObserver(observer) }
    }
    val scroll=rememberScrollState()
    var showPermissions by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().imePadding().scrollDecoration(scroll).verticalScroll(scroll).padding(24.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
        Text(stringResource(LocalizedStrings.ui_quick_setup),style=MaterialTheme.typography.headlineLarge)
        SettingsActionButton(stringResource(LocalizedStrings.ui_check_all_permits)) { showPermissions = true }
        if (showPermissions) {
            FrostedAlertDialog(
                onDismissRequest = { showPermissions = false },
                title = { Text(stringResource(LocalizedStrings.ui_submarine_permissions)) },
                text = {
                    val permissionsScroll=rememberScrollState()
                    Column(Modifier.scrollDecoration(permissionsScroll,transparentEdges=true).verticalScroll(permissionsScroll),
                        verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        results.forEach { result ->
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = MaterialTheme.shapes.medium,
                                color = MaterialTheme.colorScheme.surfaceContainerHighest
                            ) {
                                Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    if (result.allowed != null) Icon(
                                        if (result.allowed) Icons.Outlined.Check else Icons.Outlined.Close,
                                        contentDescription = null,
                                        tint = if (result.allowed) Color(0xFF30994B) else Color(0xFFDC4545)
                                    )
                                    Column {
                                        Text(stringResource(result.label), style = MaterialTheme.typography.titleSmall)
                                        Text(stringResource(result.detail), style = MaterialTheme.typography.bodySmall)
                                        if (result.allowed != true) {
                                            val fallback = result.permissions.isNotEmpty() && result.permissions.all { it in blocked }
                                            SettingsActionButton(if (fallback || result.allowed == null) stringResource(LocalizedStrings.ui_open_the_settings) else stringResource(LocalizedStrings.ui_grant_permission)) {
                                                if (fallback) openSettings(result) else request(result)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                },
                confirmButton = { SettingsActionButton(stringResource(LocalizedStrings.ui_done)) { showPermissions = false } }
            )
        }
        SettingsHeading(stringResource(LocalizedStrings.ui_1_the_login_and_the_exchange_folder))
        YandexSetup()
        DiskHistoryRestoreSettings()
        val state by repo.state.collectAsState()
        var invitationHosting by remember { mutableStateOf(false) }
        val invitationClient=(context.applicationContext as app.submarine.SubmarineApp).publicGroupJoin
        if(invitationHosting) InvitationHostingDialog(repo,invitationClient) { invitationHosting=false }
        if(!app.submarine.BuildConfig.GROUP_BOT) DirectMessagePrioritySettings(repo,state)
        SettingsHeading(stringResource(LocalizedStrings.ui_2_notifications_and_background_work))
        EconomyReceptionSettings(showHintWhenOff=true)
        app.submarine.push.PushRelaySettings(compact=true,showSwitch=true)
        PermissionSettings {MessageNotifications.update(context,repo)}
        SettingsHeading(stringResource(LocalizedStrings.ui_microphone_camera_and_photographs))
        results.take(3).forEach { result ->
            OutlinedButton(enabled = result.allowed != true, onClick = {
                if (result.permissions.all { it in blocked }) openSettings(result) else request(result)
            }) {
                val label=stringResource(result.label)
                Text(if(result.allowed==true) stringResource(LocalizedStrings.ui_1_s_permitted,label)
                    else stringResource(LocalizedStrings.ui_permission_1_s,label))
            }
        }
        SettingsHint(stringResource(LocalizedStrings.ui_for_documents_android_opens_a_system_file))
        SettingsHeading(stringResource(LocalizedStrings.ui_4_type_of_incoming_call))
        IncomingCallSettings(showHeading=false)
        SettingsHeading(stringResource(LocalizedStrings.ui_submarine_updates))
        val updateState by repo.state.collectAsState()
        val updateScope = rememberCoroutineScope()
        Toggle(stringResource(LocalizedStrings.ui_check_for_updates_at_launch), updateState.checkUpdatesOnLaunch) { value ->
            updateScope.launch { repo.checkUpdatesOnLaunch(value) }
        }
        val installAllowed = remember(revision) { context.packageManager.canRequestPackageInstalls() }
        if (installAllowed) SettingsHint(stringResource(LocalizedStrings.ui_installation_of_updates_permitted))
        else SettingsActionButton(stringResource(LocalizedStrings.ui_allow_installation_of_updates)) {
            openSettings(PermissionResult(LocalizedStrings.permission_install_updates,false,updatePermissionIntent(context)))
        }
        Spacer(Modifier.height(12.dp))
        SettingsHeading("Облачные приглашения (необязательно)")
        InvitationHostingMenuOption(state) { invitationHosting=true }
        SettingsHint("Сервер позволяет создавать ссылки для двустороннего добавления контактов и вступления в группы. Получатель отправляет заявку, владелец подтверждает её. Обычные QR-приглашения работают и без этой настройки.")
        Spacer(Modifier.height(12.dp))
        SettingsHeading(stringResource(LocalizedStrings.ui_5_vk_turn_optionally))
        VkTurnSettings()
    }
}

private data class PermissionResult(
    @androidx.annotation.StringRes val label: Int,
    val allowed: Boolean?,
    val settings: Intent,
    @androidx.annotation.StringRes val detail: Int = when (allowed) {
        true -> LocalizedStrings.permission_allowed
        false -> LocalizedStrings.permission_off
        null -> LocalizedStrings.permission_unknown
    },
    val permissions: List<String> = emptyList()
)

private fun applicationDetails(context: Context) =
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))

private fun permissionReport(context: Context): List<PermissionResult> {
    fun granted(permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    val sdk = Build.VERSION.SDK_INT
    val details = applicationDetails(context)
    val photos = granted(if (sdk >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE)
    val selected = sdk >= 34 && granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
    val notifications = context.getSystemService(NotificationManager::class.java)
    val notificationSettings = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    return buildList {
        add(PermissionResult(LocalizedStrings.permission_microphone, granted(Manifest.permission.RECORD_AUDIO), details, permissions = listOf(Manifest.permission.RECORD_AUDIO)))
        add(PermissionResult(LocalizedStrings.permission_camera, granted(Manifest.permission.CAMERA), details, permissions = listOf(Manifest.permission.CAMERA)))
        add(PermissionResult(LocalizedStrings.permission_photos, photos || selected, details, when {
            photos -> LocalizedStrings.permission_all_photos
            selected -> LocalizedStrings.permission_selected_photos
            else -> LocalizedStrings.permission_off
        }, permissions = when {
            sdk >= 34 -> listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            sdk >= 33 -> listOf(Manifest.permission.READ_MEDIA_IMAGES)
            else -> listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }))
        add(PermissionResult(LocalizedStrings.permission_notifications, NotificationManagerCompat.from(context).areNotificationsEnabled(), notificationSettings,
            permissions = if (sdk >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()))
        add(PermissionResult(LocalizedStrings.permission_install_updates, context.packageManager.canRequestPackageInstalls(), updatePermissionIntent(context)))
        add(PermissionResult(LocalizedStrings.permission_battery,
            context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName),
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, details.data)))
        add(PermissionResult(LocalizedStrings.permission_overlay, Settings.canDrawOverlays(context),
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, details.data)))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) add(PermissionResult(LocalizedStrings.permission_full_screen, notifications.canUseFullScreenIntent(),
            Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, details.data)))
        if (sdk >= 36) {
            // This public API was added after the project's compile SDK.
            val promoted = runCatching { NotificationManager::class.java.getMethod("canPostPromotedNotifications").invoke(notifications) as Boolean }.getOrNull()
            add(PermissionResult(LocalizedStrings.permission_promoted, promoted,
                Intent("android.settings.APP_NOTIFICATION_PROMOTION_SETTINGS").putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)))
        }
    }
}
