package app.submarine

import app.submarine.ui.SettingsHint
import app.submarine.ui.Toggle
import android.app.*
import android.content.Context
import android.media.AudioAttributes
import android.media.RingtoneManager
import androidx.compose.runtime.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext

object AlertSettings {
    const val MAX_CALL_BRIGHTNESS = "call_max_brightness"
    fun maxCallBrightness(context: Context) = context.getSharedPreferences("alerts",0).getBoolean(MAX_CALL_BRIGHTNESS,false)
    fun showMessageContent(context: Context) = context.getSharedPreferences("alerts",0).getBoolean("message_preview",true)
    fun enabled(context: Context,key: String) = context.getSharedPreferences("alerts",0).getBoolean(key,true)
    fun channel(context: Context,call: Boolean): String {
        val prefix = if(call) "call" else "message"
        val sound = enabled(context,"${prefix}_sound"); val vibration = enabled(context,"${prefix}_vibration")
        val id = "${prefix}_alerts_${sound}_${vibration}"
        val channel = NotificationChannel(id,if(call) "Входящие звонки" else "Входящие сообщения",NotificationManager.IMPORTANCE_HIGH)
        channel.enableVibration(vibration)
        channel.setSound(if(sound) RingtoneManager.getDefaultUri(if(call) RingtoneManager.TYPE_RINGTONE else RingtoneManager.TYPE_NOTIFICATION) else null,
            AudioAttributes.Builder().setUsage(if(call) AudioAttributes.USAGE_NOTIFICATION_RINGTONE else AudioAttributes.USAGE_NOTIFICATION).build())
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        return id
    }
}
@Composable fun AlertPreferences() {
    val context = LocalContext.current
    Column {
        SoundOptions(listOf("call_sound" to "Звук звонков","call_vibration" to "Вибрация звонков","message_sound" to "Звук сообщений","message_vibration" to "Вибрация сообщений"))
        app.submarine.ui.SettingsHeading("Конфиденциальность уведомлений")
        Spacer(Modifier.height(12.dp))
        var preview by remember { mutableStateOf(AlertSettings.showMessageContent(context)) }
        Toggle("Показывать содержимое сообщений",preview) { enabled ->
                preview = enabled
                context.getSharedPreferences("alerts",0).edit().putBoolean("message_preview",enabled).apply()
                MessageNotifications.update(context,(context.applicationContext as SubmarineApp).repository,refresh = true)
            }
        SettingsHint("Когда включено, в уведомлениях видны сообщения и кнопки «Прочитать» и «Ответить». Когда выключено — только количество новых сообщений.")
    }
}

@Composable private fun SoundOptions(options:List<Pair<String,String>>) {
    val context=LocalContext.current
    app.submarine.ui.SettingsHeading("Звуки и вибрация")
    Spacer(Modifier.height(12.dp))
    options.forEach { (key,label) ->
        var checked by remember { mutableStateOf(AlertSettings.enabled(context,key)) }
        Toggle(label,checked) { checked = it; context.getSharedPreferences("alerts",0).edit().putBoolean(key,it).apply() }
    }
}

@Composable fun CallAlertPreferences() {
    val context=LocalContext.current
    Column {

        Spacer(Modifier.height(16.dp))
        app.submarine.ui.SettingsHeading("Экран при звонке")
        var maximum by remember { mutableStateOf(AlertSettings.maxCallBrightness(context)) }
        Toggle("Максимальная яркость при входящем вызове",maximum) { value ->
                maximum=value
                context.getSharedPreferences("alerts",0).edit().putBoolean(AlertSettings.MAX_CALL_BRIGHTNESS,value).apply()
            }
        SettingsHint("Если выключено, экран проснётся с обычной яркостью.")
        Spacer(Modifier.height(16.dp))
    }
}

