package app.submarine.ui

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
        Text("Быстрая настройка",style=MaterialTheme.typography.headlineLarge)
        SettingsActionButton("Проверить все разрешения") { showPermissions = true }
        if (showPermissions) {
            FrostedAlertDialog(
                onDismissRequest = { showPermissions = false },
                title = { Text("Разрешения Submarine") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
                                        Text(result.label, style = MaterialTheme.typography.titleSmall)
                                        Text(result.detail, style = MaterialTheme.typography.bodySmall)
                                        if (result.allowed != true) {
                                            val fallback = result.permissions.isNotEmpty() && result.permissions.all { it in blocked }
                                            SettingsActionButton(if (fallback || result.allowed == null) "Открыть настройки" else "Дать разрешение") {
                                                if (fallback) openSettings(result) else request(result)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                },
                confirmButton = { SettingsActionButton("Готово") { showPermissions = false } }
            )
        }
        SettingsHeading("1. Вход и папка обмена")
        YandexSetup()
        SettingsHeading("2. Уведомления и работа в фоне")
        BackgroundReceptionSettings()
        PermissionSettings {MessageNotifications.update(context,repo)}
        SettingsHeading("3. Микрофон, камера и фотографии")
        results.take(3).forEach { result ->
            OutlinedButton(enabled = result.allowed != true, onClick = {
                if (result.permissions.all { it in blocked }) openSettings(result) else request(result)
            }) { Text(if (result.allowed == true) "${result.label} · разрешено" else "Разрешить: ${result.label}") }
        }
        SettingsHint("Для документов Android открывает системный выбор файла. Доступ ко всему хранилищу не требуется.")
        SettingsHeading("4. Вид входящего вызова")
        IncomingCallSettings(showHeading=false)
        SettingsHeading("Обновления Submarine")
        val updateState by repo.state.collectAsState()
        val updateScope = rememberCoroutineScope()
        Toggle("Проверять обновления при запуске", updateState.checkUpdatesOnLaunch) { value ->
            updateScope.launch { repo.checkUpdatesOnLaunch(value) }
        }
        val installAllowed = remember(revision) { context.packageManager.canRequestPackageInstalls() }
        if (installAllowed) SettingsHint("Установка обновлений разрешена")
        else SettingsActionButton("Разрешить установку обновлений") {
            openSettings(PermissionResult("Установка обновлений", false, updatePermissionIntent(context)))
        }
        SettingsHeading("5. VK TURN · по желанию")
        VkTurnSettings()
    }
}

private data class PermissionResult(
    val label: String,
    val allowed: Boolean?,
    val settings: Intent,
    val detail: String = when (allowed) {
        true -> "Разрешено"
        false -> "Выключено"
        null -> "Не удалось проверить"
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
        add(PermissionResult("Микрофон", granted(Manifest.permission.RECORD_AUDIO), details, permissions = listOf(Manifest.permission.RECORD_AUDIO)))
        add(PermissionResult("Камера", granted(Manifest.permission.CAMERA), details, permissions = listOf(Manifest.permission.CAMERA)))
        add(PermissionResult("Фотографии", photos || selected, details, when {
            photos -> "Все фотографии"
            selected -> "Только выбранные фотографии"
            else -> "Выключено"
        }, permissions = when {
            sdk >= 34 -> listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            sdk >= 33 -> listOf(Manifest.permission.READ_MEDIA_IMAGES)
            else -> listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }))
        add(PermissionResult("Уведомления", NotificationManagerCompat.from(context).areNotificationsEnabled(), notificationSettings,
            permissions = if (sdk >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()))
        add(PermissionResult("Установка обновлений", context.packageManager.canRequestPackageInstalls(), updatePermissionIntent(context)))
        add(PermissionResult("Работа без ограничений батареи",
            context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName),
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, details.data)))
        add(PermissionResult("Показ поверх других приложений", Settings.canDrawOverlays(context),
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, details.data)))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) add(PermissionResult("Полноэкранные вызовы", notifications.canUseFullScreenIntent(),
            Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, details.data)))
        if (sdk >= 36) {
            // This public API was added after the project's compile SDK.
            val promoted = runCatching { NotificationManager::class.java.getMethod("canPostPromotedNotifications").invoke(notifications) as Boolean }.getOrNull()
            add(PermissionResult("Расширенные текущие уведомления", promoted,
                Intent("android.settings.APP_NOTIFICATION_PROMOTION_SETTINGS").putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)))
        }
    }
}
