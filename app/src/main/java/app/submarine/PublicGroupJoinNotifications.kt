package app.submarine

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.submarine.net.GroupJoinReview

internal class PublicGroupJoinNotifications(private val app:SubmarineApp) {
    private val channel="public_group_applications"
    private val manager=app.getSystemService(NotificationManager::class.java)
    private val seen=app.getSharedPreferences("public-group-applications",Context.MODE_PRIVATE)

    @Synchronized fun update(group:String,review:List<GroupJoinReview>) {
        val tag="group-applications/$group"
        if(review.isEmpty()) {
            manager.cancel(tag,4)
            return
        }
        if(app.profileSession.signedOut.value || !manager.areNotificationsEnabled() ||
            Build.VERSION.SDK_INT>=33 && ContextCompat.checkSelfPermission(app,Manifest.permission.POST_NOTIFICATIONS)
                !=PackageManager.PERMISSION_GRANTED) return
        val ids=review.map { it.request }.toSet()
        val old=seen.getStringSet(app.repository.identity.id,emptySet()).orEmpty()
        val active=manager.activeNotifications.any { it.tag==tag && it.id==4 }
        if(ids.all { it in old } && !active) return
        if(manager.getNotificationChannel(channel)==null) {
            manager.createNotificationChannel(NotificationChannel(channel,"Заявки в группы",NotificationManager.IMPORTANCE_DEFAULT))
        }
        val intent=Intent(app,MainActivity::class.java).setData(Uri.parse("submarine://group-applications/$group"))
            .putExtra("chat",group).putExtra("group-applications",group)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val action=PendingIntent.getActivity(app,0,intent,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notice=NotificationCompat.Builder(app,channel).setSmallIcon(LauncherIcons.notificationIcon(app))
            .setContentTitle("Заявки на вступление")
            .setContentText("Откройте Submarine, чтобы рассмотреть заявки").setNumber(ids.size)
            .setContentIntent(action).setAutoCancel(true).setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).build()
        try {
            manager.notify(tag,4,notice)
            seen.edit().putStringSet(app.repository.identity.id,((old-ids).toList().takeLast(512-ids.size)+ids).toSet()).apply()
        } catch(_:SecurityException) { /* Notification permission may change during sync. */ }
    }
}
