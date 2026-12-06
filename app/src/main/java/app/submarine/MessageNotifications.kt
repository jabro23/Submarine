package app.submarine

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import app.submarine.core.*
import app.submarine.data.Repository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

object MessageNotifications {
    private const val CHANNEL = "messages"
    private val posted = mutableMapOf<String,List<String>>()
    @Synchronized fun update(context: Context, repo: Repository,refresh: Boolean = false) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL,context.getString(R.string.chat_list_default_title),NotificationManager.IMPORTANCE_HIGH))
        if(Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context,Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val preview = AlertSettings.showMessageContent(context)
        val state = repo.state.value
        for(peer in state.peers) {
            val unread = unreadMessages(state,peer.id,repo.identity.id)
            if(unread.isEmpty()) { manager.cancel(peer.id,1); posted.remove(peer.id); continue }
            val ids = unread.map { it.base.id }
            if(!refresh && posted[peer.id] == ids) continue
            val open = Intent(context,MainActivity::class.java).setData(Uri.parse("submarine://chat/${peer.id}"))
                .putExtra("chat",peer.id).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            fun action(kind: String, mutable: Boolean): PendingIntent {
                val intent = Intent(context,NotificationActionReceiver::class.java)
                    .setAction(kind).setData(Uri.parse("submarine://notification/$kind/${peer.id}"))
                    .putExtra("chat",peer.id).putStringArrayListExtra("ids",ArrayList(ids.takeLast(1000)))
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if(mutable && Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else if(mutable) 0 else PendingIntent.FLAG_IMMUTABLE)
                return PendingIntent.getBroadcast(context,0,intent,flags)
            }
            val replyLabel=context.getString(R.string.ui_answer_2)
            val reply = NotificationCompat.Action.Builder(R.drawable.ic_submarine,replyLabel,action("reply",true))
                .addRemoteInput(RemoteInput.Builder("text").setLabel(replyLabel).build()).setAllowGeneratedReplies(false).build()
            fun summary(message: Message): String = buildString {
                val invite=groupInvitationPreview(message.text)
                if(invite!=null) append(context.getString(R.string.notification_group_invite,invite.title))
                else if(message.text.isNotBlank()) append(message.text.take(1000))
                message.base.attachment?.let { file ->
                    if(isNotEmpty()) append("\n")
                    append(when {
                        file.isVideoCircle -> context.getString(R.string.ui_video_message)
                        file.mime=="image/gif" -> "GIF"
                        file.mime.startsWith("image/") -> context.getString(R.string.notification_photo)
                        file.mime.startsWith("video/") -> context.getString(R.string.notification_video)
                        else -> context.getString(R.string.notification_file,file.name.take(180))
                    })
                }
            }.ifBlank { context.getString(R.string.extra_message) }
            val builder = NotificationCompat.Builder(context,AlertSettings.channel(context,false)).setSmallIcon(LauncherIcons.notificationIcon(context))
                .setContentTitle(peer.displayName).setContentText(if(preview) summary(unread.last()) else context.getString(R.string.notification_new_count,unread.size))
                .setNumber(unread.size).setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(PendingIntent.getActivity(context,0,open,PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
                .setAutoCancel(true)
            if(preview) {
                val style = NotificationCompat.MessagingStyle(androidx.core.app.Person.Builder().setName(state.name.ifBlank { context.getString(R.string.notification_self) }).build())
                val sender = androidx.core.app.Person.Builder().setName(peer.displayName).setKey(peer.id).build()
                unread.takeLast(10).forEach { style.addMessage(summary(it),it.timelineTime,sender) }
                builder.setStyle(style).addAction(R.drawable.ic_submarine,context.getString(R.string.notification_mark_read),action("read",false)).addAction(reply)
            }
            if(refresh) builder.setSilent(true)
            manager.notify(peer.id,1,builder.build()); posted[peer.id] = ids
        }
    }
}

class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context,intent: Intent) {
        val peer = intent.getStringExtra("chat") ?: return
        val kind = intent.action ?: return
        if(kind !in setOf("read","reply")) return
        val ids = intent.getStringArrayListExtra("ids")?.toSet() ?: return
        val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence("text")?.toString()
        val pending = goAsync()
        CoroutineScope(SupervisorJob()+Dispatchers.IO).launch {
            try {
                withTimeout(8_000) {
                    val repo = (context.applicationContext as SubmarineApp).repository
                    repo.ready.first { it }
                    check(repo.state.value.peers.any { it.id == peer })
                    if(kind == "reply") { require(!text.isNullOrBlank() && text.length <= 16_000); repo.send(peer,text) }
                    repo.read(peer,ids)
                    context.getSystemService(NotificationManager::class.java).cancel(peer,1)
                    MessageNotifications.update(context,repo)
                }
            } catch(_: Exception) {
                // Keep unread notification if persistence fails; never acknowledge unsaved actions.
            } finally { pending.finish() }
        }
    }
}
