package app.submarine

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.submarine.core.GroupJoinReview

internal class PublicGroupJoinNotifications(private val app:SubmarineApp) {
    private val channel="public_group_applications"
    private val manager=app.getSystemService(NotificationManager::class.java)

    fun update(group:String,review:List<GroupJoinReview>) = updateReview(group,review)
    fun updateContacts(review:List<GroupJoinReview>) = updateReview(null,review)

    @Synchronized private fun updateReview(group:String?,review:List<GroupJoinReview>) {
        val tag=if(group==null) "contact-applications" else "group-applications/$group"
        val noticeChannel=if(group==null) "public_contact_applications" else channel
        if(review.isEmpty()) {
            manager.cancel(tag,4)
            return
        }
        if(app.profileSession.signedOut.value || !manager.areNotificationsEnabled() ||
            Build.VERSION.SDK_INT>=33 && ContextCompat.checkSelfPermission(app,Manifest.permission.POST_NOTIFICATIONS)
                !=PackageManager.PERMISSION_GRANTED) return
        val count=review.size
        val active=manager.activeNotifications.firstOrNull { it.tag==tag && it.id==4 }?.notification
        if(active?.number==count && active.flags and android.app.Notification.FLAG_ONGOING_EVENT!=0) return
        if(manager.getNotificationChannel(noticeChannel)==null) {
            val name=if(group==null) "Заявки в контакты" else "Заявки в группы"
            manager.createNotificationChannel(NotificationChannel(noticeChannel,name,NotificationManager.IMPORTANCE_DEFAULT))
        }
        val intent=Intent(app,MainActivity::class.java).setData(Uri.parse(
            if(group==null) "submarine://contact-applications" else "submarine://group-applications/$group"))
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if(group==null) intent.putExtra("contact-applications",true)
        else intent.putExtra("chat",group).putExtra("group-applications",group)
        val action=PendingIntent.getActivity(app,0,intent,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notice=NotificationCompat.Builder(app,noticeChannel).setSmallIcon(LauncherIcons.notificationIcon(app))
            .setContentTitle(if(group==null) "Заявки в контакты" else "Заявки на вступление")
            .setContentText("Нажмите, чтобы рассмотреть заявки").setNumber(count)
            .setContentIntent(action).setOngoing(true).setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).build()
        try {
            manager.notify(tag,4,notice)
        } catch(_:SecurityException) { /* Notification permission may change during sync. */ }
    }
}
