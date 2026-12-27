package app.submarine

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import app.submarine.core.*
import app.submarine.data.Repository
import app.submarine.data.hideNotificationContent
import app.submarine.net.digest
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

object MessageNotifications {
    internal const val BADGE_DISMISSED="app.submarine.BADGE_DISMISSED"
    private val vivo=Build.MANUFACTURER.equals("vivo",ignoreCase=true)
    private var lastBadge:Pair<String,Int>?=null

    internal fun dismissal(context:Context,id:String):PendingIntent? {
        if(!vivo) return null
        val intent=Intent(context,NotificationActionReceiver::class.java).setAction(BADGE_DISMISSED)
            .setData(Uri.fromParts("submarine",id,null))
        return PendingIntent.getBroadcast(context,0,intent,PendingIntent.FLAG_IMMUTABLE)
    }

    @Synchronized internal fun updateBadge(context:Context,clear:Boolean=false) {
        if(!vivo) return
        val manager=context.getSystemService(NotificationManager::class.java)
        val count=if(clear || !manager.areNotificationsEnabled()) 0 else manager.activeNotifications.sumOf { entry ->
            val notice=entry.notification
            if(entry.tag==null || notice.flags and Notification.FLAG_GROUP_SUMMARY!=0 ||
                manager.getNotificationChannel(notice.channelId)?.canShowBadge()!=true) 0
            else when {
                entry.id==1 && notice.category==Notification.CATEGORY_MESSAGE -> notice.number.coerceAtLeast(0)
                entry.id==CONTACT_REQUEST_ID && entry.tag?.startsWith("contact-request/")==true -> 1
                entry.id==4 && notice.channelId in listOf("public_contact_applications","public_group_applications") ->
                    notice.number.coerceAtLeast(1)
                notice.category==Notification.CATEGORY_MISSED_CALL -> 1
                else -> 0
            }
        }
        val component=context.packageName+if(LauncherIcons.usesPixel(context)) ".LauncherPixel" else ".LauncherRounded"
        val badge=component to count
        if(badge==lastBadge) return
        val intent=Intent("launcher.action.CHANGE_APPLICATION_NOTIFICATION_NUM")
            .setPackage("com.vivo.abe")
            .putExtra("packageName",context.packageName)
            .putExtra("className",component)
            .putExtra("notificationNum",count)
        try {
            context.sendBroadcast(intent)
            lastBadge=badge
        } catch (_:SecurityException) {
            // Some Vivo firmware versions restrict launcher broadcasts.
        }
    }
    private data class InvitationAction(val group:String,val message:String)
    private data class Posted(val ids:List<String>,val protected:Boolean,val preview:Boolean,val silent:Boolean,val suppressed:Boolean,
        val invitation:InvitationAction?)
    private data class PreviewLine(val sender:String,val text:String,val timestamp:Long)
    private data class ContactNotice(val request:String,val preview:Boolean,val silent:Boolean,val suppressed:Boolean)
    private val posted = mutableMapOf<String,Posted>()
    private val postedContactRequests=mutableMapOf<String,ContactNotice>()
    private var savedLedger:NotificationLedger?=null
    private const val CONTACT_REQUEST_ID=2

    private fun contactTag(group:String,actor:String)="contact-request/$group/$actor"

    private fun appProtected(context:Context):Boolean {
        val app=context.applicationContext as SubmarineApp
        if(app.profileSession.signedOut.value) return true
        return app.appLock.state.value.hideNotificationContent(BackgroundConnection.visible)
    }

    internal fun protected(context:Context):Boolean =
        context.getSystemService(KeyguardManager::class.java).isDeviceLocked || appProtected(context)

    @Synchronized fun update(context: Context, repo: Repository,refresh: Boolean = false) {
        if((context.applicationContext as? SubmarineApp)?.profileSession?.signedOut?.value==true) return
        val manager = context.getSystemService(NotificationManager::class.java)
        if(Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context,Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        // Android selects the public version on the secure lock screen. Keep the private preview
        // available so SystemUI can reveal the same notification as soon as the device is unlocked.
        val protected=appProtected(context)
        val preview = !protected && AlertSettings.showMessageContent(context)
        val quiet=BackgroundConnection.visible && !protected
        val state = repo.state.value
        val available=state.peers.mapTo(hashSetOf()) { it.id }.apply { addAll(state.groups.map { it.id }) }
        val active=manager.activeNotifications
        val activeByTag=active.associateBy { it.id to it.tag }
        val ledgerStore=context.getSharedPreferences("posted-message-alerts",Context.MODE_PRIVATE)
        val ledger=savedLedger ?: NotificationLedger(ledgerStore.getString("recency",null)).also { savedLedger=it }
        val migrationCutoff=System.currentTimeMillis()-120_000L
        fun alertKey(tag:String,id:String)=digest("${repo.identity.id}/$tag/$id".toByteArray()).take(32)
        fun alertKeys(tag:String,ids:List<String>)=ids.takeLast(1000).map { alertKey(tag,it) }
        val stale=(posted.keys+active.asSequence()
            .filter { it.id==1 }.mapNotNull { it.tag }.toList()).filter { it !in available }.distinct()
        for(id in stale) { manager.cancel(id,1); posted.remove(id) }
        fun post(id:String,title:String,ids:List<String>,headline:Pair<String,Long>?,group:Boolean=false,invitation:InvitationAction?=null,
            canReply:Boolean=true,
            history:()->List<PreviewLine>) {
            val policy=state.conversationAlerts[id] ?: ConversationAlert()
            if(ids.isEmpty()) { manager.cancel(id,1); posted.remove(id); return }
            val suppressed=policy.suppress(System.currentTimeMillis())
            val entry=Posted(ids,protected,preview,policy.silent,suppressed,invitation)
            val previous=posted[id]
            if(!refresh && previous==entry) return
            if(suppressed) {
                manager.cancel(id,1)
                posted[id]=entry
                return
            }
            val keys=alertKeys(id,ids)
            val headlineKey=headline?.first?.let { alertKey(id,it) }
            val latestAt=headline?.second ?: 0L
            val existing=activeByTag[1 to id]?.notification
            val presentation=ledger.presentation(keys,existing!=null,quiet || refresh || previous?.ids==ids,headlineKey)
            if(presentation==NotificationPresentation.SKIP) {
                posted[id]=entry
                return
            }
            val destination=invitation?.group?.takeIf { preview } ?: id
            val open = Intent(context,MainActivity::class.java).setData(Uri.parse("submarine://chat/$destination"))
                .putExtra("chat",destination).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val openAction=PendingIntent.getActivity(context,0,open,PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            fun action(kind: String, mutable: Boolean): PendingIntent {
                val intent = Intent(context,NotificationActionReceiver::class.java)
                    .setAction(kind).setData(Uri.parse("submarine://notification/$kind/$id/${invitation?.message.orEmpty()}"))
                    .putExtra("chat",id).putExtra("group",group).putStringArrayListExtra("ids",ArrayList(ids.takeLast(1000)))
                if(kind in setOf("accept_invitation","decline_invitation") && invitation!=null) {
                    intent.putExtra("invitation_group",invitation.group).putExtra("invitation_message",invitation.message)
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if(mutable && Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else if(mutable) 0 else PendingIntent.FLAG_IMMUTABLE)
                return PendingIntent.getBroadcast(context,0,intent,flags)
            }
            val count=context.getString(R.string.notification_new_count,ids.size)
            val appName=context.applicationInfo.loadLabel(context.packageManager)
            val updating=presentation==NotificationPresentation.SILENT
            val channel=if(updating) existing?.channelId ?: AlertSettings.quietMessageChannel(context)
                else AlertSettings.channel(context,false,withoutSound=policy.silent)
            val icon=LauncherIcons.notificationIcon(context)
            val public=NotificationCompat.Builder(context,channel).setSmallIcon(icon)
                .setContentTitle(appName).setContentText(count).setWhen(latestAt).setShowWhen(latestAt>0).build()
            val lines=if(preview) history() else emptyList()
            val builder=NotificationCompat.Builder(context,channel).setSmallIcon(icon)
                .setContentTitle(if(protected) appName else title).setContentText(lines.lastOrNull()?.text ?: count)
                .setNumber(ids.size).setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setWhen(latestAt).setShowWhen(latestAt>0).setOnlyAlertOnce(updating)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(public)
                .setContentIntent(openAction)
                .setAutoCancel(true)
                .setDeleteIntent(dismissal(context,id))
            if(preview) {
                if(invitation!=null) {
                    val accept=action("accept_invitation",false)
                    val decline=action("decline_invitation",false)
                    fun invitationView(actions:Boolean,showOpen:Boolean=actions)=RemoteViews(context.packageName,R.layout.notification_group_invite).apply {
                        setTextViewText(R.id.invitation_title,title)
                        setTextViewText(R.id.invitation_summary,lines.lastOrNull()?.text ?: count)
                        setViewVisibility(R.id.invitation_actions,if(actions) View.VISIBLE else View.GONE)
                        setViewVisibility(R.id.invitation_open,if(showOpen) View.VISIBLE else View.GONE)
                        if(showOpen) setOnClickPendingIntent(R.id.invitation_open,openAction)
                        if(actions) {
                            setOnClickPendingIntent(R.id.invitation_accept,accept)
                            setOnClickPendingIntent(R.id.invitation_decline,decline)
                        }
                    }
                    builder.setStyle(NotificationCompat.DecoratedCustomViewStyle())
                        .setCustomContentView(invitationView(false))
                        .setCustomBigContentView(invitationView(true))
                        .setCustomHeadsUpContentView(invitationView(true,showOpen=false))
                } else {
                    val self=androidx.core.app.Person.Builder().setName(state.name.ifBlank { context.getString(R.string.notification_self) }).build()
                    val style=NotificationCompat.MessagingStyle(self).setConversationTitle(title).setGroupConversation(group)
                    for(line in lines) {
                        style.addMessage(line.text,line.timestamp,androidx.core.app.Person.Builder().setName(line.sender).build())
                    }
                    builder.setStyle(style)
                    if(canReply) {
                        val replyLabel=context.getString(R.string.ui_answer_2)
                        val reply=NotificationCompat.Action.Builder(R.drawable.ic_submarine,replyLabel,action("reply",true))
                            .addRemoteInput(RemoteInput.Builder("text").setLabel(replyLabel).build()).setAllowGeneratedReplies(false).build()
                        builder.addAction(R.drawable.ic_submarine,context.getString(R.string.notification_mark_read),action("read",false)).addAction(reply)
                    }
                }
            }
            if(updating) builder.setSilent(true)
            manager.notify(id,1,builder.build()); posted[id]=entry
            ledger.record(if(headlineKey==null || headlineKey in keys) keys else keys+headlineKey)
        }
        for(peer in state.peers) {
            val unread = unreadMessages(state,peer.id,repo.identity.id)
            if(ledger.migrating) ledger.migratePreviouslyReceived(alertKeys(peer.id,
                unread.filter { it.timelineTime<migrationCutoff }.map { it.base.id }))
            fun summary(message: Message): String = buildString {
                val invite=groupInvitationPreview(message.text)
                if(radiogramText(message.text)!=null) append("Радиограмма")
                else if(invite!=null) append(context.getString(R.string.notification_group_invite,invite.title))
                else if(message.text.isNotBlank()) append(message.text.take(1000))
                message.base.attachment?.let { file ->
                    if(isNotEmpty()) append("\n")
                    append(when {
                        file.mime=="audio/x-submarine-voice" -> context.getString(R.string.ui_voice_message)
                        file.isVideoCircle -> context.getString(R.string.ui_video_message)
                        file.mime=="image/gif" -> "GIF"
                        file.mime.startsWith("image/") -> context.getString(R.string.notification_photo)
                        file.mime.startsWith("video/") -> context.getString(R.string.notification_video)
                        else -> context.getString(R.string.notification_file,file.name.take(180))
                    })
                }
            }.ifBlank { context.getString(R.string.extra_message) }
            val latest=unread.lastOrNull()
            val invitation=latest?.let { message ->
                state.pendingGroupInvitation(message,repo.identity.id)?.let { InvitationAction(it.id,message.base.id) }
            }
            post(peer.id,peer.displayName,unread.map { it.base.id },latest?.let { it.base.id to it.timelineTime },
                invitation=invitation) {
                unread.takeLast(10).map { PreviewLine(peer.displayName,summary(it),it.timelineTime) }
            }
        }
        val activeNotices=hashSetOf<String>()
        for(group in state.groups) {
            val unread=if(group.closed || group.invited) emptyList() else state.unreadGroupLines(group)
            if(ledger.migrating) ledger.migratePreviouslyReceived(alertKeys(group.id,
                unread.filter { it.time<migrationCutoff }.map { it.id }))
            val proposals=if(group.closed || group.invited || group.admin!=repo.identity.id) emptyList() else
                group.invitationProposals.filter { it.status==GroupProposalStatus.WAITING && it.proposer in group.members }
            val relayInvite=group.relayRequest?.takeIf { group.invited && !group.closed && !group.relayAccepted &&
                group.relayExpiresAt>=System.currentTimeMillis() }
            val headline=(unread.map { it.id to it.time }+proposals.map { it.id to it.updatedAt }+
                listOfNotNull(relayInvite?.let { it to (group.relayExpiresAt-GROUP_RELAY_GRANT_MS) }))
                .asReversed().maxByOrNull { it.second }
            post(group.id,group.title,unread.map { it.id }+proposals.map { it.id }+listOfNotNull(relayInvite),
                headline,group=true,canReply=unread.isNotEmpty()) {
                (unread.map { line ->
                    PreviewLine(line.name,(if(radiogramText(line.text)!=null) "Радиограмма" else line.text).ifBlank { when {
                        line.attachment?.isVideoCircle==true -> context.getString(R.string.ui_video_message)
                        line.attachment?.mime=="audio/x-submarine-voice" -> context.getString(R.string.ui_voice_message)
                        else -> line.attachment?.name ?: context.getString(R.string.extra_message)
                    } }.take(1000),line.time)
                }+proposals.map { request ->
                    PreviewLine(group.contactApplicantName(request.proposer),
                        context.getString(R.string.group_proposal_notification,request.name),request.updatedAt)
                }+listOfNotNull(relayInvite?.let {
                    PreviewLine(group.scopedInvitationKeys[group.admin]?.name ?: group.title,
                        context.getString(R.string.ui_invitation),group.relayExpiresAt-GROUP_RELAY_GRANT_MS)
                })).sortedBy { it.timestamp }.takeLast(10)
            }
            if(repo.identity.id !in group.members) continue
            for(actor in group.pendingContactApplicants()) {
                val tag=contactTag(group.id,actor)
                activeNotices+=tag
                val token=digest(group.contactRequests.getValue(actor).encodeToByteArray())
                val policy=state.conversationAlerts[group.id] ?: ConversationAlert()
                val entry=ContactNotice(token,preview,policy.silent,policy.suppress(System.currentTimeMillis()))
                val previous=postedContactRequests[tag]
                if(!refresh && previous==entry) continue
                if(entry.suppressed) {
                    manager.cancel(tag,CONTACT_REQUEST_ID)
                    postedContactRequests[tag]=entry
                    continue
                }
                val keys=alertKeys(tag,listOf(token))
                val existing=activeByTag[CONTACT_REQUEST_ID to tag]?.notification
                val presentation=ledger.presentation(keys,existing!=null,
                    quiet || refresh || previous?.request==token)
                if(presentation==NotificationPresentation.SKIP) {
                    postedContactRequests[tag]=entry
                    continue
                }
                fun action(kind:String):PendingIntent {
                    val intent=Intent(context,NotificationActionReceiver::class.java).setAction(kind)
                        .setData(Uri.parse("submarine://notification/$kind/${group.id}/$actor/$token"))
                        .putExtra("chat",group.id).putExtra("group",true)
                        .putExtra("request_actor",actor).putExtra("request_token",token)
                    return PendingIntent.getBroadcast(context,0,intent,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                }
                val updating=presentation==NotificationPresentation.SILENT
                val channel=if(updating) existing?.channelId ?: AlertSettings.quietMessageChannel(context)
                    else AlertSettings.channel(context,false,withoutSound=policy.silent)
                val icon=LauncherIcons.notificationIcon(context)
                val generic=context.getString(R.string.notification_group_contact_request)
                val appName=context.applicationInfo.loadLabel(context.packageManager)
                val public=NotificationCompat.Builder(context,channel).setSmallIcon(icon)
                    .setContentTitle(appName).setContentText(generic).build()
                val open=Intent(context,MainActivity::class.java).setData(Uri.parse("submarine://chat/${group.id}"))
                    .putExtra("chat",group.id).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                val notice=NotificationCompat.Builder(context,channel).setSmallIcon(icon)
                    .setContentTitle(if(preview) group.title else appName)
                    .setContentText(if(preview) context.getString(R.string.group_contact_request_from,group.contactApplicantName(actor)) else generic)
                    .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(public).setAutoCancel(true)
                    .setDeleteIntent(dismissal(context,tag))
                    .setOnlyAlertOnce(updating)
                    .setContentIntent(PendingIntent.getActivity(context,0,open,PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
                if(preview) notice
                    .addAction(R.drawable.ic_submarine,context.getString(R.string.group_accept_request),action("accept_group_contact"))
                    .addAction(R.drawable.ic_submarine,context.getString(R.string.group_decline_contact_request),action("decline_group_contact"))
                if(updating) {
                    existing?.let { notice.setWhen(it.`when`) }
                    notice.setSilent(true)
                }
                manager.notify(tag,CONTACT_REQUEST_ID,notice.build())
                postedContactRequests[tag]=entry
                ledger.record(keys)
            }
        }
        val knownContactNotices=postedContactRequests.keys+active.asSequence()
            .filter { it.id==CONTACT_REQUEST_ID }.mapNotNull { it.tag }
            .filter { it.startsWith("contact-request/") }.toList()
        for(tag in knownContactNotices) if(tag !in activeNotices) {
            manager.cancel(tag,CONTACT_REQUEST_ID)
            postedContactRequests.remove(tag)
        }
        updateBadge(context)
        if(ledger.changed) {
            ledgerStore.edit().putString("recency",ledger.serialize()).apply()
            ledger.persisted()
        }
    }

    @Synchronized internal fun resetPostedState() {
        posted.clear()
        postedContactRequests.clear()
    }
}

class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context,intent: Intent) {
        if(intent.action==MessageNotifications.BADGE_DISMISSED) {
            MessageNotifications.updateBadge(context)
            return
        }
        val peer = intent.getStringExtra("chat") ?: return
        val kind = intent.action ?: return
        val contactAction=kind=="accept_group_contact" || kind=="decline_group_contact"
        val inviteAction=kind=="accept_invitation" || kind=="decline_invitation"
        if(!contactAction && !inviteAction && kind !in setOf("read","reply")) return
        if(MessageNotifications.protected(context) || !AlertSettings.showMessageContent(context)) return
        val ids = if(contactAction) emptySet() else intent.getStringArrayListExtra("ids")?.toSet() ?: return
        val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence("text")?.toString()
        val pending = goAsync()
        CoroutineScope(SupervisorJob()+Dispatchers.IO).launch {
            try {
                withTimeout(8_000) {
                    val repo = (context.applicationContext as SubmarineApp).repository
                    repo.ready.first { it }
                    check(!MessageNotifications.protected(context) && AlertSettings.showMessageContent(context))
                    check(repo.state.value.conversationAlerts[peer]?.suppress(System.currentTimeMillis())!=true)
                    val group=intent.getBooleanExtra("group",false)
                    val knownConversation=if(group) {
                        repo.state.value.groups.any { it.id==peer && !it.closed && !it.invited }
                    } else {
                        repo.state.value.peers.any { it.id==peer }
                    }
                    check(knownConversation)
                    if(contactAction) {
                        check(group)
                        val actor=requireNotNull(intent.getStringExtra("request_actor"))
                        val token=requireNotNull(intent.getStringExtra("request_token"))
                        if(kind=="accept_group_contact") repo.groupContact(peer,actor,true,token)
                        else repo.declineGroupContact(peer,actor,token)
                        MessageNotifications.update(context,repo)
                        return@withTimeout
                    }
                    if(kind=="reply") {
                        require(!text.isNullOrBlank() && text.length<=16_000)
                        if(group) repo.sendGroup(peer,text,emptyList()) else repo.send(peer,text)
                    }
                    if(inviteAction) {
                        check(!group)
                        val groupId=requireNotNull(intent.getStringExtra("invitation_group"))
                        val messageId=requireNotNull(intent.getStringExtra("invitation_message"))
                        check(messageId in ids)
                        repo.respondToGroupInvitation(peer,groupId,accept=kind=="accept_invitation",messageId=messageId)
                    }
                    if(group) repo.seeGroupMessages(peer,ids) else repo.read(peer,ids)
                    context.getSystemService(NotificationManager::class.java).cancel(peer,1)
                    MessageNotifications.update(context,repo)
                }
            } catch(_: Exception) {
                // Keep unread notification if persistence fails; never acknowledge unsaved actions.
            } finally { pending.finish() }
        }
    }
}
