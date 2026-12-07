package app.submarine

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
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
    fun channel(context: Context,call: Boolean,withoutSound:Boolean=false): String {
        val prefix = if(call) "call" else "message"
        val sound = !withoutSound && enabled(context,"${prefix}_sound"); val vibration = enabled(context,"${prefix}_vibration")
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
    Column {
        SoundOptions(listOf("call_sound" to "Звук звонков","call_vibration" to "Вибрация звонков","message_sound" to "Звук сообщений","message_vibration" to "Вибрация сообщений"))
    }
}

@Composable internal fun NotificationPrivacyPreferences() {
    val context = LocalContext.current
    Column {
        app.submarine.ui.SettingsHeading(stringResource(LocalizedStrings.ui_confidentiality_of_notices))
        Spacer(Modifier.height(12.dp))
        var preview by remember { mutableStateOf(AlertSettings.showMessageContent(context)) }
        Toggle(stringResource(LocalizedStrings.ui_display_the_contents_of_messages),preview) { enabled ->
                preview = enabled
                context.getSharedPreferences("alerts",0).edit().putBoolean("message_preview",enabled).apply()
                MessageNotifications.update(context,(context.applicationContext as SubmarineApp).repository,refresh = true)
            }
        SettingsHint(stringResource(LocalizedStrings.ui_when_it_s_turned_on_the_notifications))
    }
}

@Composable private fun SoundOptions(options:List<Pair<String,String>>) {
    val context=LocalContext.current
    app.submarine.ui.SettingsHeading(stringResource(LocalizedStrings.ui_sound_and_vibration))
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
        app.submarine.ui.SettingsHeading(stringResource(LocalizedStrings.ui_screen_on_call))
        var maximum by remember { mutableStateOf(AlertSettings.maxCallBrightness(context)) }
        Toggle(stringResource(LocalizedStrings.ui_maximum_brightness_at_incoming_call),maximum) { value ->
                maximum=value
                context.getSharedPreferences("alerts",0).edit().putBoolean(AlertSettings.MAX_CALL_BRIGHTNESS,value).apply()
            }
        SettingsHint(stringResource(LocalizedStrings.ui_if_turned_off_the_screen_will_wake))
        Spacer(Modifier.height(16.dp))
    }
}

