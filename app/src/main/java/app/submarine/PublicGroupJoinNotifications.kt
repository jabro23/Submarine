package app.submarine

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.submarine.core.GroupJoinReview
import kotlinx.coroutines.*

internal class PublicGroupJoinNotifications(private val app:SubmarineApp) {
    private val channel="public_group_applications"
    private val manager=app.getSystemService(NotificationManager::class.java)
    private val last=mutableMapOf<String,String>()

    fun update(group:String,review:List<GroupJoinReview>) = updateReview(group,review)
    fun updateContacts(review:List<GroupJoinReview>) = updateReview(null,review)

    fun updateHostingSession(expired:Boolean) {
        val tag="invitation-hosting-session"
        if(!expired || app.profileSession.signedOut.value) {
            manager.cancel(tag,5)
            return
        }
        if(!manager.areNotificationsEnabled()) return
        val noticeChannel="public_contact_applications"
        if(manager.getNotificationChannel(noticeChannel)==null)
            manager.createNotificationChannel(NotificationChannel(noticeChannel,"Заявки в контакты",NotificationManager.IMPORTANCE_DEFAULT))
        val screen=Intent(app,MainActivity::class.java).setData(Uri.parse("submarine://contact-applications"))
            .putExtra("contact-applications",true).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val action=PendingIntent.getActivity(app,5,screen,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notice=NotificationCompat.Builder(app,noticeChannel).setSmallIcon(LauncherIcons.notificationIcon(app))
            .setContentTitle("Требуется вход в PythonAnywhere")
            .setContentText("Веб-сессия автопродления истекла. Откройте настройки сервера.")
            .setContentIntent(action).setOnlyAlertOnce(true).setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).build()
        runCatching { manager.notify(tag,5,notice) }
    }

    @Synchronized private fun updateReview(group:String?,review:List<GroupJoinReview>) {
        val tag=if(group==null) "contact-applications" else "group-applications/$group"
        val noticeChannel=if(group==null) "public_contact_applications" else channel
        if(review.isEmpty()) {
            last.remove(tag)
            manager.cancel(tag,4)
            MessageNotifications.updateBadge(app)
            return
        }
        if(app.profileSession.signedOut.value || !manager.areNotificationsEnabled() ||
            Build.VERSION.SDK_INT>=33 && ContextCompat.checkSelfPermission(app,Manifest.permission.POST_NOTIFICATIONS)
                !=PackageManager.PERMISSION_GRANTED) return
        val count=review.size
        val protected=MessageNotifications.protected(app) || !AlertSettings.showMessageContent(app)
        val first=review.first()
        val decision=app.repository.state.value.invitationDecisions.any { it.review==first }
        val fingerprint="$count|${first.request}|$protected|$decision"
        if(last[tag]==fingerprint && manager.activeNotifications.any { it.tag==tag && it.id==4 }) return
        last[tag]=fingerprint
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
        val public=NotificationCompat.Builder(app,noticeChannel).setSmallIcon(LauncherIcons.notificationIcon(app))
            .setContentTitle("Submarine").setContentText("Новые заявки. Откройте приложение.").setContentIntent(action).build()
        val builder=NotificationCompat.Builder(app,noticeChannel).setSmallIcon(LauncherIcons.notificationIcon(app))
            .setContentTitle(if(group==null) "Заявки в контакты" else "Заявки на вступление")
            .setContentText(if(protected) "Откройте приложение для просмотра" else first.guest.name).setNumber(count)
            .setContentIntent(action).setOngoing(true).setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(public)
        if(!protected && !decision) for(approve in listOf(true,false)) {
            val reply=Intent(app,PublicInvitationActionReceiver::class.java).apply {
                data=Uri.parse("submarine://invitation-decision/${first.request}/$approve")
                putExtra("url",first.url)
                putExtra("request",first.request)
                putExtra("group",group)
                putExtra("approve",approve)
            }
            val pending=PendingIntent.getBroadcast(app,0,reply,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            builder.addAction(0,if(approve) "Одобрить" else "Отклонить",pending)
        }
        val notice=builder.build()
        try {
            manager.notify(tag,4,notice)
            MessageNotifications.updateBadge(app)
        } catch(_:SecurityException) { /* Notification permission may change during sync. */ }
    }
}

class PublicInvitationActionReceiver:BroadcastReceiver() {
    override fun onReceive(context:Context,intent:Intent) {
        val app=context.applicationContext as? SubmarineApp ?: return
        val group=intent.getStringExtra("group")
        val url=intent.getStringExtra("url") ?: return
        val request=intent.getStringExtra("request") ?: return
        val approve=intent.getBooleanExtra("approve",false)
        if(MessageNotifications.protected(app) || !AlertSettings.showMessageContent(app)) {
            val screen=Intent(app,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            if(group==null) screen.putExtra("contact-applications",true)
            else screen.putExtra("chat",group).putExtra("group-applications",group)
            runCatching { app.startActivity(screen) }
            return
        }
        val pending=goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val state=app.repository.state.value
                val review=state.invitationReviews[url].orEmpty().firstOrNull { it.request==request } ?: return@launch
                if(state.invitationDecisions.any { it.review==review } || MessageNotifications.protected(app)) return@launch
                if(group==null) app.publicGroupJoin.decideContact(review,approve)
                else app.publicGroupJoin.decide(group,review,approve)
            } catch(_:Exception) { /* Decisions already committed are retried by the regular poll. */ }
            finally { pending.finish() }
        }
    }
}
