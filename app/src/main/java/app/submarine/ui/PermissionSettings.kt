package app.submarine.ui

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
        }) { Text(if(notifications) "Уведомления разрешены" else "Включить уведомления") }
        OutlinedButton(enabled = !background,onClick = {
            runCatching { context.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,Uri.parse("package:${context.packageName}"))) }
                .onFailure { context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }) { Text(if(background) "Фоновая работа разрешена" else "Разрешить работу в фоне") }
        SettingsHint("Снимает ограничение экономии батареи. Системные ограничения Android и настройки автозапуска производителя могут сохраняться.")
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
        val observer=LifecycleEventObserver { _,event -> if(event==Lifecycle.Event.ON_RESUME) { overlays = Settings.canDrawOverlays(context); fullScreenAllowed = Build.VERSION.SDK_INT < 34 || context.getSystemService(android.app.NotificationManager::class.java).canUseFullScreenIntent() } }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    Column(verticalArrangement=Arrangement.spacedBy(10.dp)) {
        if(showHeading) SettingsHeading("Входящие звонки")
        SettingsHint("У звонков отдельное громкое уведомление с кнопками «Ответить» и «Отклонить». Тихое уведомление фоновой связи относится к другому каналу.")
        OutlinedButton(onClick = {
            context.startActivity(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE,context.packageName).putExtra(Settings.EXTRA_CHANNEL_ID,app.submarine.AlertSettings.channel(context,true)))
        }) { Text("Настроить уведомления звонков") }
        Toggle("Входящий звонок в мини-окне",overlayEnabled,enabled=overlays) { value -> calls.setOverlayEnabled(value); overlayEnabled = calls.overlayEnabled(); fullScreen = calls.fullScreenEnabled() }
        OutlinedButton(enabled = !overlays,onClick = {
            context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,Uri.parse("package:${context.packageName}")))
        }) { Text(if(overlays) "Показ поверх приложений разрешён" else "Разрешить показ поверх приложений") }
        if (!overlays && Build.VERSION.SDK_INT >= 33) {
            SettingsHint("Начиная с Android 13 система может ограничивать доступ к отдельным настройкам. Если Android блокирует переключатель, откройте настройки телефона → Приложения → Submarine. На экране «О приложении» нажмите ⋮ и выберите «Удалить ограничения в настройках» или «Разрешить доступ к настройкам». Затем вернитесь сюда, нажмите «Разрешить показ поверх приложений» и включите переключатель.")
        }
        TextButton(onClick = {
            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
        }) { Text("Открыть сведения о Submarine") }
        SettingsHint("Дополнительная плашка с ответом и отклонением. На экране блокировки её показ зависит от Android; системное уведомление остаётся доступным. Ответ открывает Submarine: при включённой защите сначала потребуется разблокировка приложения.")
        Toggle("Полноэкранный входящий вызов",fullScreen) { calls.setFullScreenEnabled(it); fullScreen = calls.fullScreenEnabled(); overlayEnabled = calls.overlayEnabled() }
        if(Build.VERSION.SDK_INT >= 34) OutlinedButton(enabled = !fullScreenAllowed,onClick = {
            context.startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,Uri.parse("package:${context.packageName}")))
        }) { Text(if(fullScreenAllowed) "Полноэкранные вызовы разрешены" else "Разрешить полноэкранные вызовы") }
        SettingsHint("Android решает, открыть экран вызова или показать всплывающее уведомление. Обычно полный экран доступен при заблокированном или выключенном экране; поверх работающего приложения система может оставить плашку. Защита Submarine паролем сохраняется.")
    }
}
