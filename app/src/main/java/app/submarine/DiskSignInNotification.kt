package app.submarine

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.submarine.core.Kind
import app.submarine.core.VaultState
import app.submarine.core.eventById
import app.submarine.core.isGroupWire

internal const val OPEN_DISK_SIGN_IN="open-disk-sign-in"

internal fun VaultState.hasUnsentDiskMessages(uploaded:Set<String>,self:String):Boolean {
    if(diskUrl.isEmpty()) return false
    return outbox.asSequence().filterNot(uploaded::contains).mapNotNull(events::eventById).any { event ->
        event.origin==self && event.chatId!=self &&
            (event.kind==Kind.MESSAGE || event.isGroupWire("say") ||
                event.isGroupWire("line") || event.isGroupWire("meshLine"))
    }
}

internal fun updateDiskSignInNotification(context:Context,needed:Boolean) {
    val manager=context.getSystemService(NotificationManager::class.java)
    val tag="disk-sign-in"
    val id=6
    if(!needed) {
        manager.cancel(tag,id)
        return
    }
    if(!manager.areNotificationsEnabled() || Build.VERSION.SDK_INT>=33 &&
        ContextCompat.checkSelfPermission(context,Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED) return
    val channel="disk_access"
    manager.createNotificationChannel(NotificationChannel(
        channel,context.getString(R.string.disk_reauth_channel),NotificationManager.IMPORTANCE_DEFAULT
    ))
    val intent=Intent(context,MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        .putExtra(OPEN_DISK_SIGN_IN,true)
    val action=PendingIntent.getActivity(context,613,intent,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    val title=context.getString(R.string.disk_reauth_title)
    val message=context.getString(R.string.disk_reauth_message)
    try {
        manager.notify(tag,id,NotificationCompat.Builder(context,channel)
            .setSmallIcon(LauncherIcons.notificationIcon(context))
            .setContentTitle(title).setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(action)
            .addAction(0,context.getString(R.string.disk_sign_in_open_action),action)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(true).setAutoCancel(true).build())
    } catch(_:SecurityException) { /* Notification permission may change during sync. */ }
}
