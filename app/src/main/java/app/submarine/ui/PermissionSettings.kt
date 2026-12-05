package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

@Composable fun PermissionSettings(onNotificationsGranted: ()->Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    fun notificationsAllowed() = NotificationManagerCompat.from(context).areNotificationsEnabled()
    fun backgroundAllowed() = context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)
    var notifications by remember { mutableStateOf(notificationsAllowed()) }
    var background by remember { mutableStateOf(backgroundAllowed()) }
    var requested by remember { mutableStateOf(false) }
    val feedback=LocalSettingsFeedback.current
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        notifications = notificationsAllowed()
        if(notifications) onNotificationsGranted() else feedback("Разрешение не выдано. Можно включить уведомления в настройках Android.",false)
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _,event -> if(event == Lifecycle.Event.ON_RESUME) { notifications = notificationsAllowed(); background = backgroundAllowed() } }
        lifecycle.addObserver(observer); onDispose { lifecycle.removeObserver(observer) }
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedButton(enabled = !notifications,onClick = {
            if(Build.VERSION.SDK_INT >= 33 && !requested) { requested=true; request.launch(Manifest.permission.POST_NOTIFICATIONS) }
            else context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE,context.packageName))
        }) { Text(if(notifications) stringResource(LocalizedStrings.ui_notifications_permitted) else stringResource(LocalizedStrings.ui_insert_notifications)) }
        OutlinedButton(enabled = !background,onClick = {
            runCatching { context.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,Uri.parse("package:${context.packageName}"))) }
                .onFailure { context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }) { Text(if(background) stringResource(LocalizedStrings.ui_background_work_allowed) else stringResource(LocalizedStrings.ui_allow_work_in_the_background)) }
        SettingsHint(stringResource(LocalizedStrings.ui_removes_battery_savings_limitation_android_system_restrictions))
    }
}

@Composable fun IncomingCallSettings(showHeading:Boolean=true) {
    val context=LocalContext.current
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    val calls = (context.applicationContext as app.submarine.SubmarineApp).incomingCalls
    var overlays by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var fullScreen by remember { mutableStateOf(calls.fullScreenEnabled()) }
    var fullScreenAllowed by remember { mutableStateOf(Build.VERSION.SDK_INT < 34 || context.getSystemService(android.app.NotificationManager::class.java).canUseFullScreenIntent()) }
    var overlayEnabled by remember { mutableStateOf(calls.overlayEnabled()) }
    DisposableEffect(lifecycle) {
        val observer=LifecycleEventObserver { _,event -> if(event==Lifecycle.Event.ON_RESUME) {
            overlays = Settings.canDrawOverlays(context)
            overlayEnabled = calls.overlayEnabled()
            fullScreenAllowed = Build.VERSION.SDK_INT < 34 || context.getSystemService(android.app.NotificationManager::class.java).canUseFullScreenIntent()
        } }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    Column(verticalArrangement=Arrangement.spacedBy(10.dp)) {
        if(showHeading) SettingsHeading(stringResource(LocalizedStrings.ui_incoming_calls))
        SettingsHint(stringResource(LocalizedStrings.ui_calls_have_a_separate_loud_notification_with))
        OutlinedButton(onClick = {
            context.startActivity(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE,context.packageName).putExtra(Settings.EXTRA_CHANNEL_ID,app.submarine.AlertSettings.channel(context,true)))
        }) { Text(stringResource(LocalizedStrings.ui_set_up_call_notifications)) }
        Toggle(stringResource(LocalizedStrings.ui_incoming_call_in_the_mini_window),overlayEnabled,enabled=overlays) { value -> calls.setOverlayEnabled(value); overlayEnabled = calls.overlayEnabled(); fullScreen = calls.fullScreenEnabled() }
        OutlinedButton(enabled = !overlays,onClick = {
            context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,Uri.parse("package:${context.packageName}")))
        }) { Text(if(overlays) stringResource(LocalizedStrings.ui_display_over_applications_allowed) else stringResource(LocalizedStrings.ui_allow_display_over_applications)) }
        if (!overlays && Build.VERSION.SDK_INT >= 33) {
            SettingsHint(stringResource(LocalizedStrings.ui_starting_with_android_13_the_system_can))
        }
        TextButton(onClick = {
            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
        }) { Text(stringResource(LocalizedStrings.ui_discover_information_about_submarine)) }
        SettingsHint(stringResource(LocalizedStrings.ui_an_additional_drop_with_a_response_and))
        Toggle(stringResource(LocalizedStrings.ui_full_screen_incoming_call),fullScreen) { calls.setFullScreenEnabled(it); fullScreen = calls.fullScreenEnabled(); overlayEnabled = calls.overlayEnabled() }
        if(Build.VERSION.SDK_INT >= 34) OutlinedButton(enabled = !fullScreenAllowed,onClick = {
            context.startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,Uri.parse("package:${context.packageName}")))
        }) { Text(if(fullScreenAllowed) stringResource(LocalizedStrings.ui_full_screen_calls_allowed) else stringResource(LocalizedStrings.ui_allow_full_screen_calls)) }
        SettingsHint(stringResource(LocalizedStrings.ui_android_decides_whether_to_open_the_call))
    }
}
