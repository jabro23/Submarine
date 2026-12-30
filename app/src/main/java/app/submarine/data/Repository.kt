package app.submarine.data

import android.graphics.Bitmap

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import app.submarine.BuildConfig
import app.submarine.TrainReminders
import app.submarine.core.*
import app.submarine.net.Identity
import app.submarine.net.digest
import app.submarine.net.LINK_PREVIEW_MIME
import app.submarine.net.firstWebLink
import app.submarine.net.makeLinkPreview
import app.submarine.net.TextHistoryEntry
import app.submarine.net.isTextHistoryEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import java.net.NetworkInterface

internal fun decisionBatch(choices:List<InvitationDecision>,schedule:Map<String,Long>,now:Long):List<InvitationDecision> =
    choices.filter { (schedule[it.review.request] ?: 0L)-now !in 1..60 }
        .sortedBy { schedule[it.review.request] ?: 0L }.take(10)

internal fun GroupWire.waitsForRoster(group:SubGroup?):Boolean {
    if(op!="meshLine" && op!="meshReaction") return false
    val epoch=if(op=="meshLine") version else members.singleOrNull()?.toLongOrNull() ?: return false
    if(epoch !in 1 until Long.MAX_VALUE-1) return false
    return group==null || !group.closed && (group.invited || epoch>(group.deliveryRoster?.version ?: group.version))
}

internal class GroupRouteNotReady(message:String):IllegalStateException(message)

class AttachmentTooLarge(val uri:Uri,val filename:String):IllegalArgumentException("«$filename» превышает лимит $MAX_ATTACHMENT_MIB МБ")

private val LIMITED_CONTROL_OPERATIONS=listOf("invite","inviteSuggest","inviteWithdraw","inviteGrant","inviteRelay",
    "inviteRelayAnswer","inviteGrantAnswer","contactAsk","contactIntro","meshRouteRepair")

class Repository(private val context: Context, identity: Identity = Identity(),
    private val incomingClock:()->Long = android.os.SystemClock::elapsedRealtime) {
    val attachmentCache by lazy { AttachmentCache(context) }
    @Volatile var identity:Identity=identity
        private set
    private var crypto:app.submarine.net.CloudCrypto?=null
    val cloudCrypto:app.submarine.net.CloudCrypto
        @Synchronized get() = crypto ?: app.submarine.net.CloudCrypto(context,identity).also {crypto=it}
    private val files = EncryptedFiles(context)
    private val attachmentVault by lazy { AttachmentVaultManager(this,files) }
    private fun attachmentDisk()=(context.applicationContext as? app.submarine.SubmarineApp)
        ?.takeIf { it.repository===this }?.disk
    internal fun attachmentArchiveStore()=checkNotNull(attachmentDisk()).attachmentArchive
    internal suspend fun attachmentArchiveAvailable():Boolean = try { attachmentDisk()?.attachmentArchiveAvailable()==true }
        catch(e:kotlinx.coroutines.CancellationException) { throw e }
        catch(_:Exception) { false }
    internal suspend fun <T> withAttachmentStateLocked(action:(VaultState)->T):T =
        receiveMutex.withLock { mutex.withLock { action(state.value) } }
    internal suspend fun attachmentVaultUsage()=attachmentVault.usage()
    internal fun attachmentFreeBytes():Long =
        runCatching { android.os.StatFs(context.filesDir.absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)
    internal fun attachmentStorageLow():Boolean =
        storagePressure(0,attachmentFreeBytes(),0,state.value.attachmentStoragePolicy.phoneMinimumMiB)
    internal fun attachmentChatActive(chat:String)=attachmentDisk()?.isAttachmentChatActive(chat)==true
    internal fun attachmentDiskPressure()=attachmentDisk()?.attachmentDiskPressure()==true
    internal suspend fun cleanUnusedAttachments(manual:Boolean=false):Long {
        if(manual && state.value.diskPath.isNotEmpty()) unusedCleanupPending(true)
        return attachmentVault.collectUnused(manual)
    }
    internal suspend fun unusedCleanupPending(pending:Boolean)=change { it.copy(unusedCleanupPending=pending) }
    internal suspend fun attachmentStoragePolicy(update:(AttachmentStoragePolicy)->AttachmentStoragePolicy)=change {
        it.copy(attachmentStoragePolicy=update(it.attachmentStoragePolicy))
    }
    internal suspend fun completeEmergencyAttachmentDelete(id:String)=change {
        it.copy(emergencyAttachmentDeletes=it.emergencyAttachmentDeletes-id)
    }
    internal fun unusedAttachmentEligible(file:Attachment,pressure:Boolean)=
        attachmentVault.unusedEligible(file,state.value,pressure)
    internal fun expectIncomingAttachment(peer:String,id:String,chat:String=peer,text:String="",immediate:Boolean=false,album:Boolean=false) {
        val app=context.applicationContext as? app.submarine.SubmarineApp ?: return
        if(app.repository!==this) return
        if(album) app.pendingIncoming.dismiss(chat,id)
        else app.pendingIncoming.expect(state.value,identity.id,chat,id,peer,true,immediate,text)
    }
    internal fun expectDiskMessage(peer:String,id:String) {
        val app=context.applicationContext as? app.submarine.SubmarineApp ?: return
        if(app.repository===this) app.pendingIncoming.expect(state.value,identity.id,peer,id,peer,false,true,"")
    }
    internal fun dismissIncomingAttachment(peer:String,id:String) {
        val app=context.applicationContext as? app.submarine.SubmarineApp ?: return
        if(app.repository===this) app.pendingIncoming.dismiss(peer,id)
    }
    internal suspend fun cleanAttachmentVault(manual:Boolean,progress:(AttachmentCleanupProgress)->Unit={}):AttachmentCleanupResult {
        if(manual) attachmentCleanupPending(true)
        val result=attachmentVault.cleanup(manual,progress)
        if(manual && !result.interrupted && !result.moreWork) attachmentCleanupPending(false)
        return result
    }
    internal suspend fun resumeAttachmentCleanup() {
        if(!state.value.attachmentCleanupPending) return
        val result=attachmentVault.cleanup(manual=true,batchLimit=4)
        if(!result.interrupted && !result.moreWork) attachmentCleanupPending(false)
    }
    internal fun hasAttachmentArchive(file:Attachment)=attachmentVault.hasArchived(file)
    internal fun hasAnyAttachmentArchives()=attachmentVault.hasRecords()
    internal suspend fun collectUnusedAttachmentArchives()=attachmentVault.collectUnused()
    internal suspend fun verifiedAttachmentArchive(file:Attachment)=attachmentVault.verifiedOnDisk(file)
    private val history = HistoryStore(context, files)
    // Keep an immediately visible value while the single writer commits edits in order.
    private val draftValues=mutableMapOf<String,String>()
    private val draftWriter=java.util.concurrent.Executors.newSingleThreadExecutor()
    @Synchronized internal fun cachedDraft(key:String):String?=draftValues[key]
    internal suspend fun draft(key:String):String=withContext(Dispatchers.IO) {
        cachedDraft(key)?.let { return@withContext it }
        val restored=if(files.exists(key)) files.read(key).toString(Charsets.UTF_8) else ""
        synchronized(this@Repository) { draftValues.getOrPut(key) { restored } }
    }
    @Synchronized fun saveDraft(key:String,text:String) {
        if(draftValues[key]==text) return
        draftValues[key]=text
        draftWriter.execute {
            if(synchronized(this) { draftValues[key]==text }) {
                if(text.isEmpty()) files.delete(key) else files.write(key,text.toByteArray())
            }
        }
    }
    private val mutex = Mutex()
    private val receiveMutex = Mutex()
    // Accessed under receiveMutex. Ordinary messages, albums and historical replay bypass this budget.
    private val incomingControlTimes=android.util.LruCache<String,ArrayDeque<Long>>(256)
    // Only appearance is needed before the encrypted history is available.
    private val startupTheme = context.getSharedPreferences("startup_theme", Context.MODE_PRIVATE)
    private val mutable = MutableStateFlow(VaultState(
        themePalette = startupTheme.getString("palette", "ocean") ?: "ocean",
        themeMode = startupTheme.getString("mode", "legacy") ?: "legacy",
        dark = startupTheme.getBoolean("dark", true)
    ))

    private fun publishState(next: VaultState) {
        val previous = mutable.value
        if (previous.themePalette != next.themePalette || previous.themeMode != next.themeMode || previous.dark != next.dark) {
            startupTheme.edit().putString("palette", next.themePalette)
                .putString("mode", next.themeMode).putBoolean("dark", next.dark).apply()
        }
        mutable.value = next
    }
    val state = mutable.asStateFlow()
    val ready = MutableStateFlow(false)
    val failure = MutableStateFlow<String?>(null)
    suspend fun load() = withContext(Dispatchers.IO) {
        try { mutex.withLock {
            if(files.exists("profile-signer")) identity=Identity(restored=app.submarine.net.TransferSigner(codec.decodeFromString(files.read("profile-signer").toString(Charsets.UTF_8))))
            val saved=history.load()
            val installing=files.exists("profile-install")
            var installed=false
            if(installing) {
                // A profile archive may only replace an empty profile. Load history first so a
                // stale install file can never overwrite an existing vault.
                if(saved==null || (!saved.profileComplete && saved.peers.isEmpty() && saved.events.isEmpty())) {
                    installProfile(codec.decodeFromString<TransferProfile>(files.read("profile-install").toString(Charsets.UTF_8)))
                    installed=true
                } else {
                    files.delete("profile-install")
                }
            }
            val current=if(installed) mutable.value else saved ?: VaultState(profileComplete=false)
            // Older versions saved the imported signer before starting the restored profile.
            val cutoff=if(current.diskHistoryCutoff==0L && current.diskPath.isNotEmpty())
                files.lastModified("profile-signer").coerceIn(0L,System.currentTimeMillis())
                else current.diskHistoryCutoff
            val migrated=current.copy(alignMessageTextRight=false,
                contactVkInvites=if(current.acceptVkInvites) current.contactVkInvites else emptyMap(),
                contactSubmarineTimer=current.contactSubmarineTimer && !current.contactSubmarineRim,
                diskHistoryCutoff=cutoff,
                groupReadIds=current.groupReadIds ?: current.groups.associate { group ->
                    group.id to group.lines.asSequence().filter { !it.system && it.author!=identity.id &&
                        it.id !in current.groupUnread[group.id].orEmpty() }.map { it.id }.toSet()
                }).migrateConversationChrome().migrateInvitationHosting()
            if(migrated!=current) history.save(migrated)
            runCatching { attachmentCache.warmPreviewDimensions() }
            publishState(migrated)
            ready.value=true
        } }
        catch (error: Exception) {
            var cause:Throwable?=error
            repeat(4) {
                val current=cause ?: return@repeat
                android.util.Log.e("SubmarineVault","History load failed: ${current.javaClass.name}")
                for(frame in current.stackTrace.take(24))
                    android.util.Log.e("SubmarineVault","  at $frame")
                cause=current.cause
            }
            failure.value = "Не удалось открыть защищённую историю. Данные сохранены; автоматический сброс отключён."
        }
    }
    private suspend fun change(block: (VaultState) -> VaultState) = withContext(Dispatchers.IO) {
        check(ready.value) { "Хранилище ещё не открыто" }
        mutex.withLock {
            val current = mutable.value
            val next = block(current)
            if (next != current) {
                history.save(next)
                publishState(next)
            }
        }
    }

    private suspend fun changeShared(receipt:String?,block:(VaultState)->VaultState):Boolean {
        var committed=false
        change { state ->
            if(receipt!=null && receipt in state.shareReceipts) return@change state
            val next=block(state)
            committed=true
            if(receipt==null) next else next.copy(shareReceipts=(next.shareReceipts+receipt).takeLast(128))
        }
        return committed
    }
    suspend fun checkUpdatesOnLaunch(enabled: Boolean) = change { it.copy(checkUpdatesOnLaunch = enabled) }
    suspend fun cacheDecryptedAttachments(enabled: Boolean) {
        change { it.copy(cacheDecryptedAttachments=enabled) }
        if(!enabled) attachmentCache.clearOriginals()
    }
    suspend fun attachmentCacheRetentionHours(hours: Int) = change {
        require(hours in attachmentCacheRetentionOptions)
        it.copy(attachmentCacheRetentionHours=hours)
    }
    suspend fun autoOffloadAttachments(enabled:Boolean) = change { it.copy(autoOffloadAttachments=enabled) }
    suspend fun attachmentCleanupPending(pending:Boolean) = change { it.copy(attachmentCleanupPending=pending) }
    suspend fun attachmentOriginalLimitMiB(limit:Int) = change {
        require(limit in attachmentOriginalLimitOptions)
        it.copy(attachmentOriginalLimitMiB=limit)
    }
    suspend fun cleanDiskCopiesAtQuota(enabled:Boolean) = change { it.copy(cleanDiskCopiesAtQuota=enabled) }
    suspend fun importChatMacro(uri:Uri):String {
        val macro=withContext(Dispatchers.IO) {
            val bytes=context.contentResolver.openInputStream(uri)?.use { input ->
                val output=java.io.ByteArrayOutputStream()
                val buffer=ByteArray(1024)
                while(true) {
                    val count=input.read(buffer)
                    if(count<0) break
                    macroRequire(output.size()+count<=8192,MacroProblem.LIMIT)
                    output.write(buffer,0,count)
                }
                output.toByteArray()
            } ?: throw MacroFailure(MacroProblem.INVALID_JSON)
            parseMacroDefinition(bytes.decodeToString())
        }
        val entry=InstalledChatMacro(macro,id=newId())
        change { state ->
            macroRequire(state.chatMacros.none { macro.command.isNotEmpty() && it.definition.command==macro.command },MacroProblem.DUPLICATE_COMMAND)
            macroRequire(state.chatMacros.none { macro.variable!=null && it.definition.variable==macro.variable },MacroProblem.DUPLICATE_VARIABLE)
            macroRequire(state.chatMacros.size<20,MacroProblem.LIMIT)
            state.copy(chatMacros=state.chatMacros+entry)
        }
        return entry.key
    }
    suspend fun enableChatMacro(key:String,enabled:Boolean)=change { state ->
        state.copy(chatMacros=state.chatMacros.map { if(it.key==key) it.copy(enabled=enabled) else it },
            macroDefinitionsChangedAt=System.currentTimeMillis()).markMacroStatusChanged(state)
    }
    suspend fun removeChatMacro(key:String)=change { state ->
        val macros=state.chatMacros.filterNot { it.key==key }
        val sources=macros.mapNotNull { it.definition.source?.cacheKey }.toSet()
        state.copy(chatMacros=macros,macroSourceValues=state.macroSourceValues.filterKeys { it in sources },
            macroDefinitionsChangedAt=System.currentTimeMillis()).markMacroStatusChanged(state)
    }

    suspend fun setMacroVariable(key:String,variable:String?)=change { state ->
        macroRequire(variable==null || state.chatMacros.none { it.key!=key && it.definition.variable==variable },MacroProblem.DUPLICATE_VARIABLE)
        val macros=state.chatMacros.map {
            if(it.key!=key) it else it.copy(definition=it.definition.copy(variable=variable).also(ChatMacro::validate))
        }
        state.copy(chatMacros=macros,macroDefinitionsChangedAt=System.currentTimeMillis())
    }

    internal suspend fun updateMacroFile(file:String,requested:Set<String>,fields:Map<String,String>,now:Long)=change { state ->
        val values=state.macroSourceValues.toMutableMap()
        val macros=state.chatMacros.map { entry ->
            val source=entry.definition.source
            if(source==null || source.file!=file || source.field !in requested) return@map entry
            val value=fields[source.field]
            val prior=values[source.cacheKey] ?: MacroValue(number=entry.number)
            values[source.cacheKey]=if(value==null) prior.copy(checkedAt=maxOf(now,prior.updatedAt),failed=true)
                else macroSample(value,now)
            if(value==null) entry else entry.copy(number=value.takeIf(::validMacroNumber))
        }
        state.copy(chatMacros=macros,macroSourceValues=values)
    }

    internal suspend fun publishMacroNumbers()=change { state ->
        val now=System.currentTimeMillis()
        if(now-state.lastMacroStatusAt<MACRO_STATUS_INTERVAL_MS) return@change state
        val updated=state.chatMacros.map { entry ->
            if(!entry.enabled) entry else entry.copy(publishedNumber=entry.number,
                publishedText=entry.definition.source?.let { state.macroSourceValues[it.cacheKey]?.text })
        }
        if(updated==state.chatMacros) state else state.copy(chatMacros=updated).markMacroStatusChanged(state)
    }

    private fun VaultState.markMacroStatusChanged(previous:VaultState):VaultState {
        if(renderLegacyStatus(status)==previous.renderLegacyStatus(previous.status)) return this
        val now=System.currentTimeMillis()
        return copy(lastMacroStatusAt=now,
            macroProfileRevision=if(macroProfileRevision>0) maxOf(now,macroProfileRevision+1) else 0)
    }

    private fun queueMacroReply(state:VaultState,chat:String,text:String,timestamp:Long,group:SubGroup?=null):VaultState {
        val now=System.currentTimeMillis()
        val macro=matchingMacro(state,text,group!=null,timestamp,now) ?: return state
        val reply=state.renderMacroReply(macro)?.take(if(group==null) 16_000 else 3_000) ?: return state
        if(group?.noAdminRelay==true && !groupRoutesCoverMembers(state,group)) return state
        val updated=if(group==null) append(state,Event(chatId=chat,origin=identity.id,timestamp=state.nextMessageTime(chat),text=reply))
            else if(BuildConfig.GROUP_BOT || group.noAdminRelay) enqueueGroupMessage(state,group,GroupWire("say",chat,reply),null)
            else adminAction(state,group,identity.id,GroupWire("say",chat,reply))
        if(updated===state) return state
        return updated.copy(lastMacroReplyAt=now,chatMacros=updated.chatMacros.map {
            if(it.key==macro.key) it.copy(lastReplyAt=now) else it
        })
    }
    suspend fun chatCardOpacity(value:Float)=change { it.copy(chatCardOpacity=value.coerceIn(.2f,1f)) }
    suspend fun compactChatList(enabled:Boolean)=change { it.copy(compactChatList=enabled) }
    suspend fun popupGlassSource(source:PopupGlassSource)=change { it.copy(popupGlassSource=source) }
    suspend fun conversationChrome(style:ConversationChrome)=change { it.copy(conversationChrome=style) }
    suspend fun showContactRowBackground(enabled:Boolean)=change { it.copy(showContactRowBackground=enabled) }
    suspend fun unreadCardWater(enabled:Boolean)=change { it.copy(unreadCardWater=enabled) }
    suspend fun sharePushDeviceStatistics(enabled:Boolean)=change { it.copy(sharePushDeviceStatistics=enabled) }
    suspend fun showCallRoute(enabled:Boolean)=change { it.copy(showCallRoute=enabled) }
    suspend fun showFloatingVideoDuration(enabled:Boolean)=change { it.copy(showFloatingVideoDuration=enabled) }
    suspend fun redUnreadBadges(enabled:Boolean)=change { it.copy(redUnreadBadges=enabled) }
    suspend fun conversationAlert(id:String,update:(ConversationAlert)->ConversationAlert)=change { state ->
        if(state.peers.none { it.id==id } && state.groups.none { it.id==id }) return@change state
        val next=update(state.conversationAlerts[id] ?: ConversationAlert())
        state.copy(conversationAlerts=if(next==ConversationAlert()) state.conversationAlerts-id else state.conversationAlerts+(id to next))
    }
    suspend fun seeGroupMessages(id:String,ids:Set<String>)=change { state ->
        val previous=state.groupUnread[id] ?: return@change state
        val remaining=previous-ids
        if(previous==remaining) state else {
            val read=state.groupReadIds.orEmpty()
            state.copy(groupUnread=if(remaining.isEmpty()) state.groupUnread-id else state.groupUnread+(id to remaining),
                groupReadIds=read+(id to (read[id].orEmpty()+(previous-remaining))))
        }
    }
    internal suspend fun seeReactions(chat:String,seen:Set<UnreadReaction>)=change { state ->
        val previous=state.unreadReactions[chat] ?: return@change state
        val remaining=previous.filterNot { it in seen }
        if(previous==remaining) state else state.withUnreadReactions(chat,remaining)
    }
    suspend fun showActivity(enabled:Boolean)=change { it.copy(showActivity=enabled) }
    suspend fun bubbleStyle(style:BubbleStyle)=change { it.copy(bubbleStyle=style) }
    suspend fun showEachMessageTime(enabled:Boolean)=change { it.copy(showEachMessageTime=enabled) }
    suspend fun openKeyboardOnReply(enabled:Boolean)=change { it.copy(openKeyboardOnReply=enabled) }
    suspend fun showMessageActionLabels(enabled:Boolean)=change { it.copy(showMessageActionLabels=enabled) }
    internal suspend fun closeVoicePlayerOnEnd(enabled:Boolean)=change { it.copy(closeVoicePlayerOnEnd=enabled) }
    internal suspend fun closeFloatingVideoOnEnd(enabled:Boolean)=change { it.copy(closeFloatingVideoOnEnd=enabled) }
    suspend fun mergeMinuteMessages(enabled:Boolean)=change { it.copy(mergeMinuteMessages=enabled) }
    suspend fun circleStabilization(enabled:Boolean)=change { it.copy(circleStabilization=enabled) }
    suspend fun circleTelephoto(enabled:Boolean)=change { it.copy(circleTelephoto=enabled) }
    suspend fun rememberCircleCamera(enabled:Boolean)=change {
        it.copy(rememberCircleCamera=enabled,lastCircleCamera=if(enabled) it.lastCircleCamera else null)
    }
    suspend fun lastCircleCamera(camera:String)=change {
        if(it.rememberCircleCamera) it.copy(lastCircleCamera=camera) else it
    }
    suspend fun showTransportNotices(enabled:Boolean)=change { it.copy(showTransportNotices=enabled) }
    suspend fun separateReactions(enabled:Boolean)=change { it.copy(separateReactions=enabled) }
    suspend fun largeReactions(enabled:Boolean)=change { it.copy(largeReactions=enabled) }
    suspend fun unlockAppearance()=change { if(it.secretAppearance) it else it.copy(secretAppearance=true,wordmarkMode=WordmarkMode.GRADIENT) }
    suspend fun resetSecretAppearance()=change { state ->
        val published=state.nickTints[identity.id]
        val tints=if(published!=null && (published.rgb>=0 || published.mode!=WordmarkMode.PLAIN)) {
            state.nickTints+(identity.id to NickTint(revision=maxOf(System.currentTimeMillis(),published.revision+1)))
        } else state.nickTints
        state.copy(secretAppearance=false,wordmarkMode=WordmarkMode.PLAIN,wordmarkSeconds=8,nickTints=tints)
    }
    suspend fun wordmark(mode:WordmarkMode,seconds:Int)=change { it.copy(wordmarkMode=mode,wordmarkSeconds=seconds.coerceIn(2,20)) }
    suspend fun nickTint(rgb:Int,mode:WordmarkMode=WordmarkMode.PLAIN,seconds:Int=8) {
        require(rgb in -1..0xffffff && seconds in 2..20)
        change { state ->
            val previous=state.nickTints[identity.id] ?: NickTint()
            val next=previous.copy(rgb=rgb,mode=mode,seconds=if(mode==WordmarkMode.PLAIN) 8 else seconds)
            if(next==previous) state else state.copy(nickTints=state.nickTints+(identity.id to next.copy(revision=maxOf(System.currentTimeMillis(),previous.revision+1))))
        }
    }
    suspend fun saveGifInCache(enabled:Boolean)=change { it.copy(saveGifInCache=enabled) }
    suspend fun sharedFileRetention(folder:String,days:Int) {
        require(folder.isNotBlank() && days in listOf(0,1,3,7,30))
        change { it.copy(sharedFileFolder=folder,sharedFileDays=days) }
    }
    suspend fun attachSavedGif(hash:String):Attachment = withContext(Dispatchers.IO) {
        val bytes=attachmentCache.gifBytes(hash)
        check(digest(bytes)==hash)
        val header=bytes.take(6).toByteArray().decodeToString()
        val mime=if(header=="GIF89a" || header=="GIF87a") "image/gif" else {
            val bounds=android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds=true }
            android.graphics.BitmapFactory.decodeByteArray(bytes,0,bytes.size,bounds)
            bounds.outMimeType?.takeIf { it in setOf("image/jpeg","image/png") } ?: error("GIF недоступна")
        }
        val attachment=Attachment(newId(),"GIF.gif",mime,bytes.size,hash)
        attachmentCache.indexMediaHeader(identity.id,attachment,bytes)
        files.write("file-${identity.id}-${attachment.id}",bytes)
        attachment
    }
    suspend fun setCallRecordingEnabled(enabled:Boolean)=change { it.copy(callRecordingEnabled=enabled) }
    suspend fun incomingVideoSpeaker(enabled:Boolean)=change { it.copy(incomingVideoSpeaker=enabled) }
    suspend fun experimentalVideo(enabled:Boolean)=change {it.copy(experimentalVideo=enabled)}
    suspend fun showPendingCount(enabled:Boolean)=change { it.copy(showPendingCount=enabled) }
    suspend fun keepOnline(enabled:Boolean)=change { it.copy(keepOnline=enabled) }
    suspend fun sendTypingStatus(enabled:Boolean)=change { it.copy(sendTypingStatus=enabled) }
    suspend fun typingStatusBelowComposer(enabled:Boolean)=change { it.copy(typingStatusBelowComposer=enabled) }
    suspend fun internetMessages(enabled:Boolean)=change { it.copy(internetMessages=enabled) }
    suspend fun yggdrasilEnabled(enabled:Boolean)=change { it.copy(yggdrasilEnabled=enabled) }
    internal suspend fun updateYggPeers(update:(app.submarine.net.YggPeerSettings)->app.submarine.net.YggPeerSettings)=
        change { it.copy(yggPeerSettings=update(it.yggPeerSettings)) }
    suspend fun directMessagePriority(priority:DirectMessagePriority)=change { it.copy(directMessagePriority=priority) }
    suspend fun chatIdlePolicy(policy:ChatIdlePolicy)=change { it.copy(chatIdlePolicy=policy.normalized()) }
    internal val yggdrasilInvitationHost=kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    internal suspend fun yggdrasilSeed():ByteArray=mutex.withLock {
        val name="yggdrasil-node-key-v1"
        if(files.exists(name)) files.read(name)
        else ByteArray(32).also { java.security.SecureRandom().nextBytes(it); files.write(name,it) }
    }
    private val yggRouteHistoryFile="yggdrasil-route-history-v1"
    private fun readYggRouteHistory()=runCatching {
        codec.decodeFromString<List<app.submarine.net.YggdrasilRouteSuccess>>(files.read(yggRouteHistoryFile).decodeToString())
    }.getOrDefault(emptyList())

    internal suspend fun previouslySuccessfulYggRoutes():List<String> = mutex.withLock {
        val contacts=state.value.peers.mapTo(hashSetOf()) { it.id }
        app.submarine.net.confirmedYggdrasilRoutes(readYggRouteHistory(),contacts,System.currentTimeMillis())
            .map { it.destination.removePrefix("key:") }.distinct().take(6)
    }

    internal suspend fun rememberSuccessfulYggRoute(contact:String,destination:String)=mutex.withLock {
        val previous=readYggRouteHistory()
        val contacts=state.value.peers.mapTo(hashSetOf()) { it.id }
        val updated=app.submarine.net.rememberYggdrasilRoute(previous,contacts,contact,destination,System.currentTimeMillis())
        if(previous!=updated) files.write(yggRouteHistoryFile,codec.encodeToString(updated).encodeToByteArray())
    }
    suspend fun directProbeOnOpen(enabled:Boolean)=change { it.copy(directProbeOnOpen=enabled) }
    suspend fun showAudioPlayhead(enabled:Boolean)=change { it.copy(showAudioPlayhead=enabled) }
    suspend fun showHeaderEqualizer(enabled:Boolean)=change { it.copy(showHeaderEqualizer=enabled) }
    suspend fun messageBubbleTint(outgoing:Boolean,rgb:Int)=change { state ->
        val tint=rgb.coerceIn(-1,0xffffff)
        if(outgoing) state.copy(outgoingBubbleTint=tint) else state.copy(incomingBubbleTint=tint)
    }

    suspend fun headerEqualizerColor(rgb:Int)=change { it.copy(headerEqualizerColor=rgb.coerceIn(-1,0xffffff)) }
    suspend fun headerEqualizerIntensity(value:Float)=change { it.copy(headerEqualizerIntensity=value.coerceIn(0f,1f)) }
    suspend fun headerEqualizerBlur(value:Float)=change { it.copy(headerEqualizerBlur=value.coerceIn(0f,MAX_HEADER_EQUALIZER_BLUR_DP)) }
    suspend fun headerEqualizerEffect(effect:HeaderEqualizerEffect)=change { it.copy(headerEqualizerEffect=effect) }
    suspend fun showHeaderTrackDetails(enabled:Boolean)=change { it.copy(showHeaderTrackDetails=enabled) }
    suspend fun showHeaderTrackBitrate(enabled:Boolean)=change { it.copy(showHeaderTrackBitrate=enabled) }
    suspend fun autoRotateScreen(enabled:Boolean)=change { it.copy(autoRotateScreen=enabled) }
    suspend fun forceAutoRotateScreen(enabled:Boolean)=change { it.copy(forceAutoRotateScreen=enabled) }
    suspend fun oceanWallpaperEnabled(list:Boolean,enabled:Boolean)=change {
        if(list) it.copy(listOceanWallpaperEnabled=enabled) else it.copy(oceanWallpaperEnabled=enabled)
    }
    suspend fun invertOceanWallpaper(dark:Boolean,enabled:Boolean)=change {
        if(dark) it.copy(invertDarkOceanWallpaper=enabled) else it.copy(invertLightOceanWallpaper=enabled)
    }
    suspend fun backgroundPollSeconds(seconds:Int)=change { require(seconds in listOf(2,15,60)); it.copy(backgroundPollSeconds=seconds) }
    @Volatile var onlineAt=0L
        private set
    fun refreshOnline() {
        val now=System.currentTimeMillis()
        if(state.value.keepOnline && state.value.peers.isNotEmpty() && now-onlineAt>=60_000) onlineAt=now
    }
    suspend fun deliveryMode(mode:String)=change { require(mode in listOf("Расширенный","Пузырьки","Галочки")); it.copy(deliveryMode=mode) }
    suspend fun showDirectDeliveryIndicator(enabled:Boolean)=change { it.copy(showDirectDeliveryIndicator=enabled) }
    suspend fun renamePeer(id:String, alias:String) = change { state ->
        val name=alias.trim()
        require(name.length<=64 && state.peers.any { it.id==id })
        state.copy(peers=state.peers.map { if(it.id==id) it.copy(localName=name) else it })
    }
    suspend fun setShowSavedChat(show:Boolean)=change { it.copy(showSavedChat=show) }
    suspend fun setAttachmentShortcut(enabled:Boolean)=change {
        it.copy(attachmentShortcut=enabled,attachmentInsideComposer=it.attachmentInsideComposer && !enabled)
    }
    suspend fun setAttachmentInsideComposer(enabled:Boolean)=change {
        it.copy(attachmentInsideComposer=enabled,attachmentShortcut=it.attachmentShortcut && !enabled)
    }
    suspend fun showContactFolders(value:Boolean)=change { it.copy(showContactFolders=value) }
    suspend fun showChatsCategoryLabel(value:Boolean)=change { it.copy(showChatsCategoryLabel=value) }
    suspend fun showCustomCategoryLabels(value:Boolean)=change { it.copy(showCustomCategoryLabels=value) }
    suspend fun showComposerMacros(value:Boolean)=change { it.copy(showComposerMacros=value) }
    internal suspend fun showComposerServiceCommands(value:Boolean)=change { it.copy(showComposerServiceCommands=value) }
    internal suspend fun enableWeatherMacro(value:Boolean)=change { it.copy(weatherMacroEnabled=value) }
    internal suspend fun enablePetKind(kind:PetKind,enabled:Boolean)=change { state ->
        val current=state.enabledPetKinds ?: if(state.petMacrosEnabled) PetKind.entries.toSet() else emptySet()
        val kinds=if(enabled) current+kind else current-kind
        state.copy(petMacrosEnabled=kinds.isNotEmpty(),enabledPetKinds=kinds,
            activePets=if(enabled) state.activePets else state.activePets-kind)
    }
    internal suspend fun selectDancer(id:String)=change { state ->
        val active=if(PetKind.DANCER in state.activePets) state.activePets+(PetKind.DANCER to id) else state.activePets
        state.copy(preferredDancer=id,activePets=active)
    }
    internal suspend fun togglePet(kind:PetKind,id:String)=change { state ->
        if(!(state.enabledPetKinds?.contains(kind) ?: state.petMacrosEnabled)) state
        else state.copy(activePets=if(state.activePets[kind]==id) state.activePets-kind else state.activePets+(kind to id),
            preferredDancer=if(kind==PetKind.DANCER) id else state.preferredDancer)
    }
    internal suspend fun updateTrainMacro(options:TrainMacroOptions) {
        var remindersChanged=false
        change {
            require(options.valid())
            require(options.command==it.trainMacro.command || it.chatMacros.none { macro -> macro.definition.command==options.command })
            remindersChanged=options.reminders!=it.trainMacro.reminders
            val sameRoute=options.from==it.trainMacro.from && options.to==it.trainMacro.to && options.stationMode==it.trainMacro.stationMode
            it.copy(trainMacro=options,trainMacroValues=it.trainMacroValues.takeIf { sameRoute }.orEmpty())
        }
        if(remindersChanged && !BuildConfig.GROUP_BOT) withContext(Dispatchers.IO) {
            TrainReminders.updateSettings(context.applicationContext,identity.id,state.value.trainMacro.reminders)
        }
    }
    internal suspend fun updateTrainValues(options:TrainMacroOptions,values:Map<String,MacroValue>)=change {
        if(it.trainMacro==options) it.copy(trainMacroValues=values.filterKeys { key -> key in TRAIN_VARIABLES }) else it
    }
    suspend fun showMacroCommandInComposer(key:String,value:Boolean)=change { state ->
        state.copy(chatMacros=state.chatMacros.map { if(it.key==key) it.copy(showCommandInComposer=value) else it })
    }
    suspend fun autoMacroEmoji(value:Boolean)=change { state ->
        if(state.autoMacroEmoji==value) state else state.copy(autoMacroEmoji=value,
            macroDefinitionsChangedAt=maxOf(System.currentTimeMillis(),state.macroDefinitionsChangedAt+1)).markMacroStatusChanged(state)
    }
    suspend fun autoMacroUnits(value:Boolean)=change { state ->
        if(state.autoMacroUnits==value) state else state.copy(autoMacroUnits=value,
            macroDefinitionsChangedAt=maxOf(System.currentTimeMillis(),state.macroDefinitionsChangedAt+1)).markMacroStatusChanged(state)
    }
    suspend fun saveContactFolder(folder:ContactFolder)=change { state ->
        require(folder.name.trim().length in 1..36 && folder.emoji.length in 1..24)
        require(state.contactFolders.size<30 || state.contactFolders.any { it.id==folder.id })
        val chats=state.peers.map { it.id }.toSet()+state.groups.filterNot { it.closed }.map { "group-"+it.id }
        val members=folder.members.intersect(chats)
        val saved=folder.copy(name=folder.name.trim(),members=members,order=folder.order.filter { it in members })
        val other=state.contactFolders.map { it.copy(members=it.members-saved.members,order=it.order-saved.members) }
        state.copy(contactFolders=if(other.any { it.id==saved.id }) other.map { if(it.id==saved.id) saved else it } else other+saved)
    }
    suspend fun orderContactFolder(id:String,order:List<String>)=change { state ->
        state.copy(contactFolders=state.contactFolders.map { folder ->
            if(folder.id==id) folder.copy(order=orderedChatKeys(folder.members.toList(),order)) else folder
        })
    }
    suspend fun conversationPanelOpacity(opacity:Float)=change { state ->
        state.copy(wallpaperPanelOpacity=state.wallpaperPanelOpacity+(CONVERSATION_PANEL_OPACITY to opacity.coerceIn(0f,1f)))
    }
    suspend fun moveContactFolder(id:String,offset:Int)=change { state ->
        val folders=state.contactFolders.toMutableList()
        val from=folders.indexOfFirst { it.id==id }
        val to=from+offset
        if(from !in folders.indices || to !in folders.indices) state
        else {
            folders.add(to,folders.removeAt(from))
            state.copy(contactFolders=folders)
        }
    }

    suspend fun deleteContactFolder(id:String)=change { state -> state.copy(contactFolders=state.contactFolders.filterNot { it.id==id }) }
    suspend fun wallpaperBrightness(screen:String,value:Float)=change { state ->
        state.copy(wallpaperBrightness=state.wallpaperBrightness+(screen to value.coerceIn(.10f,1f)))
    }
    suspend fun lastVideoMode(value:Boolean)=change { it.copy(lastVideoMode=value) }
    suspend fun setShortcutOrder(order:List<String>)=change {
        it.copy(shortcutOrder=orderedShortcuts(order).map(ChatShortcut::name))
    }
    suspend fun moveShortcut(shortcut:ChatShortcut,delta:Int)=change { state ->
        val order=orderedShortcuts(state.shortcutOrder).toMutableList()
        val index=order.indexOf(shortcut)
        val target=(index+delta).coerceIn(order.indices)
        order.removeAt(index)
        order.add(target,shortcut)
        state.copy(shortcutOrder=order.map { it.name })
    }
    suspend fun setFavoriteShortcut(enabled:Boolean)=change { it.copy(favoriteShortcut=enabled) }
    suspend fun favoriteMessage(chat:String,id:String,active:Boolean)=change { state ->
        val ids=state.chatFavorites[chat].orEmpty()
        if((id in ids)==active) return@change state
        val updated=if(active) {
            val group=state.groups.firstOrNull { it.id==chat }
            val available=if(group==null) messages(state,chat,identity.id).any { it.base.id==id && !it.deleted }
                else !group.closed && !group.invited && identity.id in group.members && id !in group.hiddenLines &&
                    group.lines.any { it.id==id && !it.system }
            require(available)
            ids+id
        } else ids-id
        state.copy(chatFavorites=if(updated.isEmpty()) state.chatFavorites-chat else state.chatFavorites+(chat to updated))
    }
    suspend fun setPinShortcut(enabled:Boolean)=change { it.copy(pinShortcut=enabled) }
    suspend fun zoomMessageMenu(enabled:Boolean)=change { it.copy(zoomMessageMenu=enabled) }
    suspend fun setExtraQuickActions(enabled:Boolean)=change { it.copy(extraQuickActions=enabled) }
    suspend fun orderChats(keys:List<String>)=change { s ->
        val visible=s.groups.filterNot { it.closed }.map { "group-"+it.id } + s.peers.map { it.id }
        s.copy(chatOrder=orderedChatKeys(visible,keys))
    }
    suspend fun react(message:Message,emoji:String)=change { s -> reacted(s,message,emoji) }

    private fun reacted(s:VaultState,message:Message,emoji:String):VaultState {
        require(emoji in reactionChoices)
        val e=message.base
        val previous=s.events.filter { it.kind==Kind.REACTION && it.chatId==e.chatId && it.origin==identity.id && it.targetAuthor==e.origin && it.messageId==e.messageId }.maxByOrNull { it.revision }
        val next=toggleReaction(previous?.reactionSelection(),emoji)
        return append(s,Event(chatId=e.chatId,origin=identity.id,kind=Kind.REACTION,targetAuthor=e.origin,messageId=e.messageId,revision=(previous?.revision?:0)+1,text=next.substringAfterLast(' '),quote=if(' ' in next) next else ""))
    }

    internal fun ownReaction(state:VaultState,message:Message):String? {
        val e=message.base
        val group=state.groups.firstOrNull { it.id==e.chatId }
        if(group!=null) return group.reactions[e.id]?.get(identity.id)
        return state.events.asSequence().filter { it.kind==Kind.REACTION && it.chatId==e.chatId &&
            it.origin==identity.id && it.targetAuthor==e.origin && it.messageId==e.messageId }
            .maxByOrNull { it.revision }?.reactionSelection()
    }

    suspend fun reactToPhotos(photos:List<Message>,emoji:String)=change { state ->
        val chat=photos.first().base.chatId
        val group=state.groups.firstOrNull { it.id==chat }
        require(photos.all { it.base.chatId==chat && !it.deleted })
        val targets=photos.distinctBy { it.base.id }
        val marked=targets.filter { emoji in ownReaction(state,it).reactionSet() }.toSet()
        val remove=marked.size==targets.size
        targets.fold(state) { current,photo ->
            if(!remove && photo in marked) current
            else if(group!=null) groupActionState(current,chat,"react",emoji,photo.base.id)
            else reacted(current,photo,emoji)
        }
    }

    private fun putGroup(s:VaultState,g:SubGroup):VaultState {
        val old=s.groups.firstOrNull { it.id==g.id }
        val clean=if(old?.lines===g.lines) g else {
            val unique=g.lines.distinctBy { it.id }
            if(unique.size==g.lines.size) g else g.copy(lines=unique)
        }
        return s.copy(groups=s.groups.filterNot { it.id==g.id }+clean)
    }
    private fun groupSend(s:VaultState,to:String,w:GroupWire,file:Attachment?=null,
        eventId:String=newId(),addPreview:Boolean=true,sentAt:Long?=null):VaultState {
        val relaysUserContent=w.op=="say" || w.op=="react" || w.op=="editLine"
        val group=if(relaysUserContent) s.groups.firstOrNull { it.id==w.group } else null
        check(group?.noAdminRelay!=true || to!=group.admin || to==identity.id) {
            context.getString(app.submarine.R.string.group_no_admin_relay_action)
        }
        val groupTime=sentAt ?: if(w.op=="say") nextGroupLineTime(requireNotNull(group)) else System.currentTimeMillis()
        val event=Event(id=eventId,chatId=to,origin=identity.id,kind=Kind.GROUP,timestamp=groupTime,attachment=file,
            text=codec.encodeToString(GroupWire.serializer(),w.forTransport()))
        require(s.peers.any { it.id==to } || s.allowsScopedGroupEvent(identity.id,to,event))
        val queued=append(s,event)
        if(!addPreview || w.op!="say" && w.op!="leave") return queued
        val current=group ?: s.groups.first { it.id==w.group }
        require(to==current.admin && identity.id in current.members)
        if(w.op=="leave") return putGroup(queued,current.copy(closed=true,members=current.members-identity.id))
        val line=GroupLine(groupLineId(event),identity.id,s.name,w.value,event.timestamp,file,album=w.albumPart(file))
        val quoted=current.lines.firstOrNull { it.id==w.author }
        val lines=current.lines+line
        return putGroup(queued,current.copy(lines=lines,pendingLineIds=(current.pendingLineIds+line.id).intersect(lines.map { it.id }.toSet()),
            forwardedLines=if(w.author=="forwarded") current.forwardedLines+line.id else current.forwardedLines,
            replies=if(quoted==null) current.replies else current.replies+(line.id to ReplyReference(quoted.id,quoted.author,radiogramPreview(quoted.text).take(500),quoted.attachment?.name.orEmpty()))))
    }
    private fun broadcastGroupEvent(state:VaultState,recipients:Collection<String>,wire:GroupWire,file:Attachment?=null):VaultState {
        if(recipients.isEmpty()) return state
        val text=codec.encodeToString(GroupWire.serializer(),wire.forTransport())
        val peers=state.peers.mapTo(hashSetOf()) { it.id }
        val ids=state.events.mapTo(hashSetOf()) { it.id }
        val events=recipients.map { peer ->
            val event=Event(chatId=peer,origin=identity.id,kind=Kind.GROUP,attachment=file,text=text)
            require(peer in peers || state.allowsScopedGroupEvent(identity.id,peer,event))
            validateEvent(event)
            check(ids.add(event.id)) { "Конфликт идентификаторов" }
            event
        }
        return state.copy(events=state.events.withEvents(events),outbox=state.outbox+events.map { it.id })
    }

    private fun groupRoster(s:VaultState,g:SubGroup,version:Long):GroupWire {
        val names=g.members.associateWith { member ->
            if(member==identity.id) s.name else s.peers.firstOrNull { it.id==member }?.name
                ?: g.scopedInvitationKeys[member]?.name.orEmpty()
        }
        return GroupWire("roster",g.id,value=g.status,members=g.members,version=version,author=codec.encodeToString(names))
    }

    private fun signGroupMembership(roster:GroupWire):GroupWire {
        val signature=Base64.encodeToString(identity.sign(roster.membershipBytes()),Base64.NO_WRAP)
        return roster.copy(op="meshMembership",author="$signature\n${roster.author}")
    }

    private fun validGroupMembership(g:SubGroup,w:GroupWire):Boolean =
        w.version in 1 until Long.MAX_VALUE-1 && w.members.size in 1..GROUP_SIZE_LIMIT &&
            g.admin in w.members && w.members.all { id ->
                id.length==64 && id.all { it in 'a'..'f' || it in '0'..'9' }
            }

    private fun applyGroupMembership(s:VaultState,g:SubGroup,w:GroupWire):VaultState {
        val updated=g.copy(status=if(w.version>=g.statusVersion) w.value.take(80) else g.status,
            statusVersion=maxOf(w.version,g.statusVersion),
            memberNames=runCatching { codec.decodeFromString<Map<String,String>>(w.author) }
                .getOrDefault(g.memberNames).filter { (id,name) -> id in w.members && name.length in 1..32 },
            requestedContacts=g.requestedContacts.intersect(w.members),
            contactRequests=g.contactRequests.filterKeys { it in w.members },
            resolvedContactRequests=g.resolvedContactRequests.filterKeys { it in w.members },
            members=w.members,invited=false,closed=identity.id !in w.members,version=w.version,
            deliveryRoster=g.deliveryRoster?.takeIf { it.version>=w.version && it.members==w.members },
            transportInvitations=g.transportInvitations.filterKeys { it in w.members },
            transportAdvertisement=g.transportAdvertisement.takeIf { w.members==g.members }.orEmpty(),
            transportRelays=g.transportRelays.filterKeys { it in w.members },
            sharedFeedPeers=g.sharedFeedPeers.intersect(w.members),
            hybridFeedPeers=g.hybridFeedPeers.intersect(w.members),hybridFeedProbes=g.hybridFeedProbes.intersect(w.members),
            progressivePeers=g.progressivePeers.intersect(w.members),
            progressiveProbes=(if(w.members==g.members) g.progressiveProbes else g.progressivePeers).intersect(w.members))
        return prepareGroupDelivery(putGroup(discardQueuedGroupContentForRemoved(s,g,w.members),updated),updated)
    }

    private fun receiveGroupMembership(s:VaultState,g:SubGroup,peer:String,w:GroupWire):VaultState {
        if(g.admin==identity.id || w.line!=null || w.version<=g.membershipProofVersion || w.version<g.version ||
            !validGroupMembership(g,w) || (w.version==g.version && w.members!=g.members) ||
            (peer!=g.admin && (g.invited || peer !in g.members || peer !in w.members))) return s
        val roster=w.copy(op="roster",author=w.author.substringAfter('\n',""))
        if(roster.author.isEmpty()) return s
        val adminKey=s.peers.firstOrNull { it.id==g.admin }?.signingKey?.takeIf { it.isNotEmpty() }
            ?: g.scopedInvitationKeys[g.admin]?.signingKey ?: return s
        if(!app.submarine.net.verifyIdentitySignature(adminKey,g.admin,roster.membershipBytes(),
                w.author.substringBefore('\n'))) return s
        val certified=g.copy(membershipProofVersion=w.version)
        val updated=if(w.version==g.version) putGroup(s,certified) else applyGroupMembership(s,certified,roster)
        val group=updated.groups.first { it.id==g.id }
        if(group.closed) return updated
        val members=(group.members-group.admin).sorted()
        val index=members.indexOf(identity.id)
        // A bounded ring spreads the signed update without each member flooding the whole group.
        val recipients=(1..minOf(3,members.size-1)).map { members[(index+it)%members.size] }
            .filter { it!=peer && hasGroupLink(updated,group,it) }
        return broadcastGroupEvent(updated,recipients,w)
    }

    private fun hasGroupLinks(s:VaultState,g:SubGroup):Boolean =
        !g.closed && !g.invited && identity.id in g.members && g.members.size>1 && s.diskUrl.isNotEmpty() &&
            (g.members-identity.id).all { id -> hasGroupLink(s,g,id) }

    private fun hasGroupLink(s:VaultState,g:SubGroup,id:String):Boolean {
        val contact=s.peers.find { it.id==id }
        return contact?.hasGroupDiskKeys()==true || g.groupDiskPeer(identity.id,id)!=null ||
            g.scopedInvitationPeer(identity.id,id)!=null
    }

    private fun directGroupReady(s:VaultState,g:SubGroup):Boolean =
        hasGroupLinks(s,g) && g.deliveryRoster?.let { it.members==g.members && it.active && identity.id in it.ready }==true

    internal fun groupAuthorRoutes(state:VaultState,group:SubGroup,allReady:Boolean=directGroupReady(state,group)):Set<String> {
        val others=group.members-identity.id
        return if(allReady) others
            else others.intersect(group.progressivePeers).filterTo(hashSetOf()) { hasGroupLink(state,group,it) }
    }

    private fun groupRoutesCoverMembers(state:VaultState,group:SubGroup):Boolean =
        group.members.size>1 && groupAuthorRoutes(state,group).size==group.members.size-1

    internal suspend fun setGroupNoAdminRelay(groupId:String,enabled:Boolean)=change { state ->
        val group=state.groups.first { it.id==groupId }
        require(!group.closed && !group.invited && identity.id in group.members)
        if(enabled && identity.id!=group.admin) {
            require(state.outbox.none { id ->
                val event=state.events.eventById(id)
                event!=null && event.origin==identity.id && event.chatId==group.admin &&
                    (event.isGroupWire("say") || event.isGroupWire("react") || event.isGroupWire("editLine")) &&
                    event.groupMailboxContentScope()==groupId
            }) { context.getString(app.submarine.R.string.group_no_admin_relay_pending) }
        }
        putGroup(state,group.copy(noAdminRelay=enabled))
    }

    internal suspend fun prepareGroupDelivery(id:String)=change { state ->
        val group=state.groups.find { it.id==id } ?: return@change state
        prepareGroupDelivery(state,group)
    }

    internal suspend fun recheckGroupRoutes(id:String)=change { state ->
        val group=state.groups.first { it.id==id }
        require(group.admin==identity.id && !group.closed && !group.invited)
        val pending=state.outbox.asSequence().mapNotNull(state.events::eventById).filter { it.isGroupWire("meshRouteRepair") }
            .filter { runCatching { codec.decodeFromString<GroupWire>(it.text).group==id }.getOrDefault(false) }.map { it.chatId }.toSet()
        val recipients=(group.members-identity.id-pending).filter { hasGroupLink(state,group,it) }
        val updated=group.copy(progressiveProbes=group.progressiveProbes.intersect(group.progressivePeers),
            hybridFeedProbes=group.hybridFeedProbes.intersect(group.hybridFeedPeers))
        val refreshed=prepareGroupDelivery(putGroup(state,updated),updated)
        broadcastGroupEvent(refreshed,recipients,GroupWire("meshRouteRepair",id,members=group.members,version=System.currentTimeMillis()))
    }

    internal suspend fun prepareGroupDeliveries()=change { state ->
        state.groups.fold(state.coalesceRouteUpdates(identity.id)) { next,group -> prepareGroupDelivery(next,group) }
    }

    private fun prepareGroupDelivery(s:VaultState,g:SubGroup):VaultState {
        val removals=queueGroupRemovals(s,g)
        val next=advertiseGroupRoute(removals,removals.groups.first { it.id==g.id })
        val prepared=announceProgressiveRoutes(next,next.groups.first { it.id==g.id })
        val routed=prepareGroupRoster(prepared,prepared.groups.first { it.id==g.id })
        return rerouteGroupContactRequests(routed,routed.groups.first { it.id==g.id })
    }

    private fun announceProgressiveRoutes(s:VaultState,g:SubGroup):VaultState {
        if(g.closed || g.invited || identity.id !in g.members || s.diskUrl.isEmpty()) return s
        val recipients=(g.members-identity.id-g.hybridFeedProbes).filter { hasGroupLink(s,g,it) }
        if(recipients.isEmpty()) return s
        val updated=g.copy(progressiveProbes=g.progressiveProbes+recipients,hybridFeedProbes=g.hybridFeedProbes+recipients)
        return broadcastGroupEvent(putGroup(s,updated),recipients,GroupWire("meshRouteAck",g.id,
            value=app.submarine.net.SHARED_GROUP_FEED,members=g.members,version=app.submarine.net.HYBRID_GROUP_FEED_VERSION))
    }

    private fun advertiseGroupRoute(s:VaultState,g:SubGroup,requestRoutes:Boolean=false):VaultState {
        if(BuildConfig.GROUP_BOT || g.closed || g.invited || identity.id !in g.members || g.members.size<3 ||
            g.admin==identity.id || s.diskUrl.isEmpty() || !hasGroupLink(s,g,g.admin)) return s
        val signature=digest((s.diskUrl+"\n"+g.members.sorted().joinToString("\n")).toByteArray())
        if(g.transportAdvertisement==signature && !requestRoutes) return s
        val signed=encodeInvitationLink(cloudCrypto.invitation(s.name,s.diskUrl))
        val next=putGroup(s,g.copy(transportAdvertisement=signature))
        return groupSend(next,g.admin,GroupWire("meshRoute",g.id,signed,members=g.members,version=System.currentTimeMillis(),author=if(requestRoutes) "requestRoutes" else ""))
    }

    private fun receiveGroupRoute(s:VaultState,g:SubGroup,peer:String,w:GroupWire):VaultState {
        if(BuildConfig.GROUP_BOT || g.invited || identity.id !in g.members || peer !in g.members ||
            w.members!=g.members || w.version !in 1..(System.currentTimeMillis()+86_400_000L)) return s
        if(w.op=="meshRoute") {
            if(g.admin!=identity.id || peer==identity.id) return s
        } else if(peer!=g.admin || g.admin==identity.id) return s
        val author=if(w.op=="meshRoute") peer else w.author
        if(author !in g.members || author==identity.id || author==g.admin ||
            w.version<=(g.transportRelays[author] ?: 0L)) return s
        val signed=runCatching { parseInvitation(w.value) }.getOrNull()
            ?.takeIf { it.fingerprint==author && it.version==2 } ?: return s
        val updated=g.copy(transportInvitations=g.transportInvitations+(author to signed),
            transportRelays=g.transportRelays+(author to w.version))
        var next=putGroup(s,updated)
        if(w.op=="meshRoute") {
            if(w.author=="requestRoutes") {
                next=shareGroupRoutes(next,updated,author,updated.members)
            }
            // A directory refresh from a returning peer does not change its own route.
            if(g.transportInvitations[author]!=signed) for(recipient in g.members-identity.id-author) {
                if(s.peers.any { it.id==recipient } || g.scopedInvitationPeer(identity.id,recipient)!=null) {
                    next=groupSend(next,recipient,w.copy(op="meshRouteRelay",author=author))
                }
            }
        }
        next=announceProgressiveRoutes(next,updated)
        val prepared=prepareGroupRoster(next,next.groups.first { it.id==g.id })
        val negotiated=rerouteGroupContactRequests(prepared,prepared.groups.first { it.id==g.id })
        val roster=updated.deliveryRoster
        if(w.op!="meshRoute" || w.author!="requestRoutes") return negotiated
        if(roster==null || roster.members!=updated.members) return negotiated.coalesceRouteUpdates(identity.id)
        val restored=groupSend(negotiated,author,GroupWire("meshRoster",g.id,members=roster.members,version=roster.version))
        val result=if(roster.active) groupSend(restored,author,GroupWire("meshActive",g.id,members=roster.members,version=roster.version)) else restored
        return result.coalesceRouteUpdates(identity.id)
    }

    private fun shareGroupRoutes(state:VaultState,group:SubGroup,recipient:String,authors:Set<String>):VaultState {
        return (authors-recipient-identity.id).fold(state) { next,author ->
            val invitation=group.transportInvitations[author] ?: return@fold next
            groupSend(next,recipient,GroupWire("meshRouteRelay",group.id,encodeInvitationLink(invitation),
                members=group.members,version=group.transportRelays[author] ?: 1L,author=author))
        }
    }

    private fun prepareGroupRoster(s:VaultState,g:SubGroup):VaultState {
        if(!hasGroupLinks(s,g)) return s
        if(g.admin!=identity.id || g.deliveryRoster?.members==g.members) return announceGroupDelivery(s,g)
        val roster=GroupDeliveryRoster(g.version+1,g.members)
        val group=g.copy(version=roster.version,deliveryRoster=roster)
        val proposed=(g.members-identity.id).fold(putGroup(s,group)) { next,peer ->
            groupSend(next,peer,GroupWire("meshRoster",g.id,members=roster.members,version=roster.version))
        }
        return announceGroupDelivery(proposed,group)
    }

    private fun announceGroupDelivery(s:VaultState,g:SubGroup):VaultState {
        if(BuildConfig.GROUP_BOT) return s
        val roster=g.deliveryRoster ?: return s
        if(roster.members!=g.members || identity.id in roster.ready || !hasGroupLinks(s,g)) return s
        val updated=g.copy(deliveryRoster=roster.copy(ready=roster.ready+identity.id))
        val local=putGroup(s,updated)
        if(g.admin==identity.id) return activateGroupDelivery(local,updated)
        return groupSend(local,g.admin,GroupWire("meshReady",g.id,members=roster.members,version=roster.version))
    }

    private fun activateGroupDelivery(s:VaultState,g:SubGroup):VaultState {
        val roster=g.deliveryRoster ?: return s
        if(g.admin!=identity.id || roster.active || !roster.ready.containsAll(roster.members)) return s
        return (g.members-identity.id).fold(putGroup(s,g.copy(deliveryRoster=roster.copy(active=true)))) { next,peer ->
            groupSend(next,peer,GroupWire("meshActive",g.id,members=roster.members,version=roster.version))
        }
    }

    private fun receiveGroupDelivery(s:VaultState,g:SubGroup,peer:String,w:GroupWire):VaultState {
        if(w.version !in 1 until Long.MAX_VALUE-1 || w.members.size !in 2..GROUP_SIZE_LIMIT ||
            identity.id !in w.members || g.admin !in w.members || peer !in w.members) return s
        val current=g.deliveryRoster
        val roster=when(w.op) {
            "meshReady" -> {
                if(g.admin!=identity.id || current==null || w.version!=current.version || w.members!=current.members ||
                    w.members!=g.members || peer in current.ready) return s
                current.copy(ready=current.ready+peer)
            }
            else -> {
                if(peer!=g.admin || w.version<g.version || w.version<(current?.version ?: 0L)) return s
                val compatible=current?.takeIf { it.version==w.version && it.members==w.members }
                if(current?.version==w.version && compatible==null) return s
                (compatible ?: GroupDeliveryRoster(w.version,w.members)).let {
                    if(w.op=="meshActive") it.copy(active=true) else it
                }
            }
        }
        val group=g.copy(deliveryRoster=roster)
        val updated=putGroup(s,group)
        return if(w.op=="meshReady") activateGroupDelivery(updated,group) else announceGroupDelivery(updated,group)
    }

    private fun discardQueuedGroupContentForRemoved(s:VaultState,group:SubGroup,members:Set<String>):VaultState {
        val removed=group.members-members
        if(removed.isEmpty()) return s
        val canceled=s.outbox.asSequence().mapNotNull(s.events::eventById).filter { event ->
            (event.chatId in removed && event.groupMailboxContentScope()==group.id) ||
                removed.any { target -> event.isGroupContactAskFor(group,target) } ||
                event.chatId in removed && groupContactOps.any(event::isGroupWire) &&
                    codec.decodeFromString<GroupWire>(event.text).group==group.id
        }.map { it.id }.toSet()
        return if(canceled.isEmpty()) s else s.copy(outbox=s.outbox-canceled)
    }

    private fun enqueueGroupMessage(s:VaultState,g:SubGroup,wire:GroupWire,file:Attachment?):VaultState {
        val full=directGroupReady(s,g)
        val others=g.members-identity.id
        val direct=groupAuthorRoutes(s,g,full)
        if(g.noAdminRelay && (direct.isEmpty() || direct!=others)) {
            throw GroupRouteNotReady(context.getString(app.submarine.R.string.group_no_admin_relay_wait))
        }
        if(direct.isEmpty()) return if(g.admin==identity.id) adminAction(s,g,identity.id,wire,file)
            else groupSend(s,g.admin,wire,file)
        val pending=others-direct
        val relayEventId=newId()
        val lineId=groupLineId(identity.id,relayEventId)
        val time=nextGroupLineTime(g)
        val row=GroupLine(lineId,identity.id,s.name,wire.value,time,file,album=wire.albumPart(file))
        val ref=g.lines.find { it.id==wire.author && !it.system }?.let {
            ReplyReference(it.id,it.author,radiogramPreview(it.text).take(500),it.attachment?.name.orEmpty())
        }
        val packet=GroupWire("meshLine",g.id,value=ref?.let { codec.encodeToString(it) }.orEmpty(),line=row,
            version=if(full) requireNotNull(g.deliveryRoster).version else PROGRESSIVE_GROUP_EPOCH,author=wire.author)
        if(pending.isNotEmpty()) {
            val relay=wire.copy(members=wire.members+pending.map { "relay:$it" })
            if(g.admin==identity.id) return broadcastGroupEvent(adminAction(s,g,identity.id,relay,file,lineId,time),direct,packet,file)
            val local=addDirectGroupLine(s,g,row,ref,wire.author=="forwarded")
            val queued=groupSend(local,g.admin,relay,file,eventId=relayEventId,addPreview=false,sentAt=time)
            return broadcastGroupEvent(queued,direct-g.admin,packet,file)
        }
        val local=addDirectGroupLine(s,g,row,ref,wire.author=="forwarded")
        return broadcastGroupEvent(local,direct,packet,file)
    }

    private fun addDirectGroupLine(s:VaultState,g:SubGroup,row:GroupLine,reply:ReplyReference?,forwarded:Boolean):VaultState {
        if(g.lines.any { it.id==row.id }) return s
        val rows=(g.lines+row).sortedWith(compareBy<GroupLine> { it.time }.thenBy { it.id })
        return putGroup(s,g.copy(lines=rows,directLines=(g.directLines+row.id).intersect(rows.map { it.id }.toSet()),
            replies=if(reply==null) g.replies else g.replies+(row.id to reply),
            forwardedLines=if(forwarded) g.forwardedLines+row.id else g.forwardedLines))
    }

    private fun groupContactRecipient(state:VaultState,group:SubGroup,target:String):String =
        if(group.admin==identity.id || state.canSendGroupContactDirect(group,identity.id,target)) target else group.admin

    private fun groupContactWire(group:SubGroup,target:String,recipient:String,op:String,value:String=""):GroupWire =
        GroupWire(op,group.id,value=value,author=if(recipient==group.admin && group.admin!=identity.id) target else identity.id)

    private fun Event.isGroupContactAskFor(group:SubGroup,target:String):Boolean {
        if(origin!=identity.id || !isGroupWire("contactAsk")) return false
        val wire=codec.decodeFromString<GroupWire>(text)
        return wire.group==group.id && (chatId==target && wire.author==identity.id || chatId==group.admin && wire.author==target)
    }

    private fun SubGroup.resolveContactRequest(actor:String):SubGroup = copy(
        contactRequests=contactRequests-actor,
        resolvedContactRequests=contactRequests[actor]?.let { resolvedContactRequests+(actor to digest(it.encodeToByteArray())) } ?: resolvedContactRequests)

    // A pending invitation may have been acknowledged by the administrator before reaching its recipient.
    private fun rerouteGroupContactRequests(state:VaultState,group:SubGroup):VaultState {
        var result=state
        for(target in group.requestedContacts) {
            if(!result.canSendGroupContactDirect(group,identity.id,target)) continue
            val queued=result.outbox.mapNotNull(result.events::eventById).filter { it.isGroupContactAskFor(group,target) }
            val viaAdmin=queued.filter { it.chatId==group.admin }
            val latest=queued.lastOrNull() ?: result.events.asReversed().firstOrNull { it.isGroupContactAskFor(group,target) }
            if(viaAdmin.isEmpty() && latest?.chatId!=group.admin) continue
            result=result.copy(outbox=result.outbox-viaAdmin.mapTo(hashSetOf()) { it.id })
            if(queued.none { it.chatId==target } && latest?.chatId==group.admin) {
                val wire=codec.decodeFromString<GroupWire>(latest.text)
                result=groupSend(result,target,groupContactWire(group,target,target,"contactAsk",wire.value))
            }
        }
        return result
    }

    suspend fun groupContact(id:String,target:String,accept:Boolean,requestDigest:String?=null)=change { state ->
        val group=state.groups.first { it.id==id }
        require(!group.closed && !group.invited && target!=identity.id && target in group.members && identity.id in group.members)
        val recipient=groupContactRecipient(state,group,target)
        val pending=state.outbox.mapNotNull(state.events::eventById).filter { it.isGroupContactAskFor(group,target) }
        if(!accept && target in group.requestedContacts && pending.any { it.chatId==recipient }) return@change state
        val next=if(accept) {
            val request=group.contactRequests.getValue(target)
            require(requestDigest==null || digest(request.encodeToByteArray())==requestDigest)
            addGroupContact(state,target,request)
        } else state
        val cleared=next.copy(outbox=next.outbox-pending.mapTo(hashSetOf()) { it.id })
        val updated=if(accept) group.resolveContactRequest(target).copy(requestedContacts=group.requestedContacts-target)
            else group.copy(requestedContacts=group.requestedContacts+target)
        val link=if(accept || target !in group.requestedContacts) invitation()
            else pending.lastOrNull()?.let { codec.decodeFromString<GroupWire>(it.text).value } ?: invitation()
        require(state.diskUrl.isNotEmpty() || addresses().isNotEmpty()) { "Для прямого приглашения подключитесь к локальной сети" }
        groupSend(putGroup(cleared,updated),recipient,groupContactWire(group,target,recipient,if(accept) "contactAccept" else "contactAsk",link))
    }

    suspend fun declineGroupContact(id:String,target:String,requestDigest:String?=null)=change { state ->
        val group=state.groups.first { it.id==id }
        require(identity.id in group.members && target in group.pendingContactApplicants() && target!=identity.id)
        val request=group.contactRequests.getValue(target)
        require(requestDigest==null || digest(request.encodeToByteArray())==requestDigest)
        val local=putGroup(state,group.resolveContactRequest(target))
        val recipient=groupContactRecipient(state,group,target)
        if(recipient!=group.admin || state.canNotifyGroupLeave(group,identity.id))
            groupSend(local,recipient,groupContactWire(group,target,recipient,"contactDecline")) else local
    }

    suspend fun withdrawGroupContact(id:String,target:String)=change { state ->
        val group=state.groups.first { it.id==id }
        require(!group.closed && !group.invited && identity.id in group.members)
        if(target !in group.requestedContacts) return@change state
        val queued=state.outbox.asSequence().mapNotNull(state.events::eventById).filter { it.isGroupContactAskFor(group,target) }.map { it.id }.toSet()
        putGroup(state.copy(outbox=state.outbox-queued),group.copy(requestedContacts=group.requestedContacts-target))
    }

    private fun receiveGroupContactForSelf(state:VaultState,group:SubGroup,actor:String,wire:GroupWire):VaultState {
        if(group.closed || group.invited || identity.id !in group.members || actor !in group.members || actor==identity.id) return state
        if(wire.op=="contactDecline") {
            if(wire.value.isNotEmpty() || actor !in group.requestedContacts) return state
            val pending=state.outbox.asSequence().mapNotNull(state.events::eventById).filter { it.isGroupContactAskFor(group,actor) }.map { it.id }.toSet()
            return putGroup(state.copy(outbox=state.outbox-pending),group.copy(requestedContacts=group.requestedContacts-actor))
        }
        if(runCatching { parseInvitation(wire.value).fingerprint }.getOrNull()!=actor) return state
        if(wire.op=="contactAsk") {
            if(group.resolvedContactRequests[actor]==digest(wire.value.encodeToByteArray())) return state
            return putGroup(state,group.copy(contactRequests=group.contactRequests+(actor to wire.value)))
        }
        if(wire.op!="contactAccept" || actor !in group.requestedContacts) return state
        val joined=runCatching { addGroupContact(state,actor,wire.value) }.getOrElse { return state }
        val pending=joined.outbox.asSequence().mapNotNull(joined.events::eventById).filter { it.isGroupContactAskFor(group,actor) }.map { it.id }.toSet()
        return putGroup(joined.copy(outbox=joined.outbox-pending),group.resolveContactRequest(actor).copy(requestedContacts=group.requestedContacts-actor))
    }

    private fun addGroupContact(state:VaultState,actor:String,link:String):VaultState {
        val invite=parseInvitation(link)
        require(invite.fingerprint==actor)
        if(state.peers.any { it.id==actor }) return state
        return withPeer(state,invite,invite.hosts.firstOrNull().orEmpty())
    }

    suspend fun shareContact(thread: String, id: String) {
        val snapshot=state.value
        val contact=snapshot.peers.first { it.id==id }
        require(contact.diskUrl.isNotEmpty()) { "Для обмена через посредника контакту нужен Яндекс Диск" }
        require(thread!=id && snapshot.peers.any { it.id==thread }) { "Карточками контактов можно делиться только в личной переписке" }
        val text=ContactCard(newId(),id,contact.name.replace('\n',' ').replace('\r',' ')).asText()
        send(thread,text)
    }

    internal suspend fun requestSharedContact(thread: String, broker: String, card: ContactCard) = change { s ->
        require(s.diskUrl.isNotEmpty()) { "Подключите Яндекс Диск, чтобы отправить подписанное приглашение" }
        require(broker!=identity.id && broker!=card.contact && card.contact!=identity.id && s.peers.none {it.id==card.contact})
        val group=s.groups.find { it.id==thread && !it.closed && identity.id in it.members && broker in it.members }
        if(group==null) require(thread==broker && s.events.any {
            it.chatId==broker && it.origin==broker && contactCard(it.text)==card
        }) else require(group.lines.any {it.author==broker && contactCard(it.text)==card})
        val route=(listOf(identity.id)+listOfNotNull(group?.admin?.takeIf { s.peers.none { p -> p.id==broker } })+listOf(broker,card.contact))
        val request=ContactIntroduction(newId(),card.token,route,invitation())
        val groupId=group?.id.orEmpty()
        require(request.valid(groupId))
        require(sharedContactRequest(s.events,card)==null) { "Запрос по этой карточке уже отправлен" }
        queueIntroduction(s,route[1],groupId,request)
    }

    internal fun sharedContactRequest(events:List<Event>,card:ContactCard):Event? = events.lastOrNull { event ->
        event.origin==identity.id && introFromEvent(event)?.second?.let { intro ->
            !intro.answer && intro.card==card.token && intro.route.first()==identity.id && intro.route.last()==card.contact
        }==true
    }

    suspend fun answerSharedContact(id: String, accept: Boolean) = change { s ->
        val request=s.contactIntroductions.getValue(id)
        val cleared=s.copy(contactIntroductions=s.contactIntroductions-id)
        if(!accept) return@change cleared
        require(s.diskUrl.isNotEmpty()) { "Подключите Яндекс Диск для ответа" }
        val received=s.events.asSequence().mapNotNull(::introFromEvent).first { it.second.id==id && !it.second.answer }
        val signed=parseInvitation(request.invitation)
        require(signed.version==2 && signed.fingerprint==request.route.first())
        val updated=if(s.peers.any { it.id==signed.fingerprint }) cleared else withPeer(cleared,signed,"")
        queueIntroduction(updated,request.route[request.route.lastIndex-1],received.first,request.copy(invitation=invitation(),answer=true))
    }

    private fun queueIntroduction(s: VaultState,to: String,group: String,message: ContactIntroduction) =
        groupSend(s,to,GroupWire("contactIntro",group,value=codec.encodeToString(message)))

    private fun introFromEvent(event: Event): Pair<String, ContactIntroduction>? {
        if(event.kind!=Kind.GROUP || !event.text.contains("\"contactIntro\"")) return null
        return runCatching {
            val wire=codec.decodeFromString<GroupWire>(event.text)
            require(wire.op=="contactIntro")
            wire.group to codec.decodeFromString<ContactIntroduction>(wire.value)
        }.getOrNull()
    }

    private fun receiveIntroduction(s: VaultState, before: VaultState, peer: String, event: Event): VaultState {
        val (groupId,intro)=introFromEvent(event) ?: return s
        if(!intro.valid(groupId)) return s
        val route=intro.route
        val index=route.indexOf(identity.id)
        val from=if(intro.answer) index+1 else index-1
        if(index<0 || route.getOrNull(from)!=peer) return s
        val inviter=if(intro.answer) route.last() else route.first()
        val signed=runCatching { parseInvitation(intro.invitation) }.getOrNull() ?: return s
        if(signed.version!=2 || signed.fingerprint!=inviter) return s

        fun known(own: Boolean) = before.events.any { recorded ->
            (!own || recorded.origin==identity.id) && introFromEvent(recorded)?.let { (group,request) ->
                group==groupId && !request.answer && request.id==intro.id && request.card==intro.card && request.route==route
            }==true
        }
        if(intro.answer) {
            if(!known(true)) return s
            if(index==0) return if(s.peers.any {it.id==signed.fingerprint}) s else withPeer(s,signed,"")
            val previous=route[index-1]
            return if(s.peers.any { it.id==previous }) queueIntroduction(s,previous,groupId,intro) else s
        }
        if(known(false)) return s
        if(index==route.lastIndex) {
            if(s.contactIntroductions.size>=20) return s
            return s.copy(contactIntroductions=s.contactIntroductions+(intro.id to intro))
        }
        val broker=route[route.lastIndex-1]
        if(index==route.lastIndex-1) {
            fun ownsCard(text: String)=contactCard(text)?.let { it.token==intro.card && it.contact==route.last() }==true
            val shared=if(groupId.isEmpty()) s.events.any {
                it.origin==identity.id && it.chatId==route.first() && it.kind==Kind.MESSAGE && ownsCard(it.text)
            } else s.groups.any { group ->
                group.id==groupId && !group.closed && route.first() in group.members &&
                    group.lines.any { it.author==identity.id && ownsCard(it.text) }
            }
            if(!shared) return s
        } else {
            if(!s.groups.any { it.id==groupId && !it.closed && it.admin==identity.id && peer in it.members && broker in it.members }) return s
        }
        val next=route[index+1]
        return if(s.peers.any {it.id==next}) queueIntroduction(s,next,groupId,intro) else s
    }

    private fun directPin(s:VaultState,chat:String,id:String,mark:PinMark):VaultState {
        val pins=s.chatPins[chat].orEmpty()
        val old=pins[id]
        if(old!=null && (old.order>mark.order || old.order==mark.order && old.actor>=mark.actor)) return s
        return s.copy(chatPins=s.chatPins+(chat to (pins+(id to mark))))
    }

    suspend fun pinMessage(chat:String,id:String,active:Boolean)=change { s ->
        require(s.events.any { it.kind==Kind.MESSAGE && it.chatId==chat && it.id==id } && id !in s.hiddenMessages)
        val order=(s.chatPins[chat]?.values?.maxOfOrNull { it.order } ?: 0L)+1
        val next=directPin(s,chat,id,PinMark(active,order,identity.id))
        if(chat==identity.id) next else groupSend(next,chat,GroupWire("directPin",id,value=active.toString(),version=order))
    }
    suspend fun createGroup(title:String,targets:Set<String>)=change { s ->
        require(title.trim().length in 1..64 && targets.isNotEmpty() && targets.size<GROUP_SIZE_LIMIT &&
            identity.id !in targets)
        val g=SubGroup(newId(),identity.id,title.trim(),setOf(identity.id),targets)
        sendGroupInvitations(putGroup(s,g),g,targets)
    }
    suspend fun inviteGroupMembers(id:String,targets:Set<String>)=change { state ->
        val group=state.groups.first { it.id==id }
        require(group.admin==identity.id && !group.closed && !group.invited)
        val new=targets-group.members-group.pending
        require(new.all { id -> state.peers.any { it.id==id } })
        require((group.members+group.pending+reservedApprovalGuests(state,id)+new).size<=GROUP_SIZE_LIMIT) {
            context.getString(app.submarine.R.string.ui_the_group_will_reach_the_limit_of)
        }
        if(new.isEmpty()) return@change state
        val updated=group.copy(pending=group.pending+new)
        sendGroupInvitations(putGroup(state,updated),updated,new)
    }

    internal suspend fun savePublicGroupReceiver(id:String,origin:String,provision:String?=null,renewalDay:Long?=null)=change { state ->
        require(state.groups.any { it.id==id && it.admin==identity.id && !it.closed && !it.invited })
        val server=groupJoinOrigin(origin)
        val keys=state.publicGroupReceiverProvisionKeys
        val dates=state.publicGroupReceiverRenewalDays
        val signedOut=state.publicGroupHostingSignedOut
        val hosting=state.invitationHosting
        val connect=hosting?.origin.isNullOrBlank() && !provision.isNullOrBlank() &&
            app.submarine.net.pythonAnywherePanel(server)!=null
        state.copy(invitationHosting=if(connect) InvitationHosting(server,groupsEnabled=true,
            contactsEnabled=state.publicContactOrigin==server) else hosting,
            publicGroupReceiverOrigins=state.publicGroupReceiverOrigins+(id to server),
            publicGroupReceiverProvisionKeys=if(provision==null) keys else keys+(server to provision),
            publicGroupReceiverRenewalDays=if(renewalDay==null) dates else dates+(server to renewalDay),
            publicGroupHostingSignedOut=if(provision!=null && app.submarine.net.pythonAnywherePanel(server)!=null)
                signedOut-server else signedOut)
    }

    internal suspend fun signOutPublicGroupHosting(id:String,origin:String) {
        if(state.value.invitationHosting?.origin==origin && state.value.publicContactOrigin==origin) {
            signOutPublicContactHosting(origin)
            return
        }
        change { state ->
        require(state.groups.any { it.id==id && it.admin==identity.id && !it.closed && !it.invited })
        val server=groupJoinOrigin(origin)
        require((state.publicGroupReceiverOrigins[id]==server || state.publicContactOrigin==server) &&
            app.submarine.net.pythonAnywherePanel(server)!=null)
        state.copy(publicGroupHostingSignedOut=state.publicGroupHostingSignedOut+server,
            invitationHosting=if(state.invitationHosting?.origin==server) InvitationHosting() else state.invitationHosting)
        }
    }

    internal suspend fun savePublicGroupReceiverRenewal(id:String,origin:String,day:Long?)=change { state ->
        require(state.groups.any { it.id==id && it.admin==identity.id && !it.closed && !it.invited })
        val server=groupJoinOrigin(origin)
        require(app.submarine.net.pythonAnywherePanel(server)!=null)
        val dates=state.publicGroupReceiverRenewalDays
        state.copy(publicGroupReceiverRenewalDays=if(day==null) dates-server else dates+(server to day))
    }

    internal suspend fun savePublicGroupLink(link:PublicGroupLink)=change { state ->
        val group=state.groups.firstOrNull { it.id==link.group }
        require(group?.admin==identity.id && (!group.closed || link.revoked))
        val others=state.publicGroupLinks.filterNot { it.url==link.url }
        require(others.size<100) { "Достигнут предел сохранённых ссылок" }
        state.copy(publicGroupLinks=others.map {
            if(it.group==link.group && !link.creating && !link.revoked && !it.revoked && !it.creating)
                it.copy(revoked=true,reviewUntil=System.currentTimeMillis()/1000+30*24*3600) else it
        }+link)
    }

    internal suspend fun savePublicContactHosting(origin:String,provision:String?=null,renewalDay:Long?=null)=change { state ->
        val server=groupJoinOrigin(origin)
        val hosting=state.invitationHosting ?: InvitationHosting()
        state.copy(publicContactOrigin=server,invitationHosting=if(hosting.origin==server) hosting.copy(contactsEnabled=true)
            else InvitationHosting(server,contactsEnabled=true,groupsEnabled=server in state.publicGroupReceiverOrigins.values),
            publicGroupReceiverProvisionKeys=if(provision==null) state.publicGroupReceiverProvisionKeys
                else state.publicGroupReceiverProvisionKeys+(server to provision),
            publicGroupReceiverRenewalDays=if(renewalDay==null) state.publicGroupReceiverRenewalDays
                else state.publicGroupReceiverRenewalDays+(server to renewalDay),
            publicGroupHostingSignedOut=if(provision==null) state.publicGroupHostingSignedOut else state.publicGroupHostingSignedOut-server)
    }

    internal suspend fun signOutPublicContactHosting(origin:String)=change { state ->
        require(state.invitationHosting?.origin==origin || state.publicContactOrigin==groupJoinOrigin(origin) || origin in state.publicGroupReceiverOrigins.values)
        state.copy(publicGroupHostingSignedOut=state.publicGroupHostingSignedOut+origin,
            publicContactOrigin=state.publicContactOrigin.takeUnless { it==origin },
            invitationHosting=if(state.invitationHosting?.origin==origin) InvitationHosting() else state.invitationHosting,
            publicGroupReceiverOrigins=state.publicGroupReceiverOrigins.filterValues { it!=origin },
            publicGroupReceiverProvisionKeys=state.publicGroupReceiverProvisionKeys-origin,
            publicGroupReceiverRenewalDays=state.publicGroupReceiverRenewalDays-origin)
    }

    internal suspend fun configureSharedInvitationHosting(origin:String,provision:String,token:String="",renewalDay:Long?=null)=change { state ->
        val server=groupJoinOrigin(origin)
        require(provision.length in 32..256)
        val previous=state.invitationHosting
        val same=previous?.origin==server
        val account=if(same) previous!!.copy(token=token.ifBlank { previous.token },
            apiRejected=token.isBlank() && previous.apiRejected,
            lastExpiryCheck=if(renewalDay!=null) System.currentTimeMillis() else previous.lastExpiryCheck)
            else InvitationHosting(server,contactsEnabled=true,groupsEnabled=true,token=token,
                lastExpiryCheck=if(renewalDay!=null) System.currentTimeMillis() else 0)
        state.copy(invitationHosting=account,publicContactOrigin=server.takeIf { account.contactsEnabled },
            publicGroupReceiverProvisionKeys=state.publicGroupReceiverProvisionKeys+(server to provision),
            publicGroupReceiverRenewalDays=if(renewalDay==null) state.publicGroupReceiverRenewalDays else state.publicGroupReceiverRenewalDays+(server to renewalDay),
            publicGroupHostingSignedOut=state.publicGroupHostingSignedOut-server)
    }

    internal suspend fun updateInvitationHosting(origin:String,update:(InvitationHosting)->InvitationHosting)=change { state ->
        val current=state.invitationHosting?.takeIf { it.origin==origin } ?: return@change state
        val next=update(current)
        state.copy(invitationHosting=next,publicContactOrigin=origin.takeIf { next.contactsEnabled })
    }

    internal suspend fun updateHostingExpiry(origin:String,token:String,day:Long?,checked:Long,renewed:Boolean=false)=change { state ->
        val account=state.invitationHosting?.takeIf { it.origin==origin && it.token==token && it.hasApiAccess } ?: return@change state
        state.copy(invitationHosting=account.copy(lastExpiryCheck=checked,
            nextRenewalDay=if(renewed) account.renewalIntervalDays?.let { java.time.LocalDate.now().toEpochDay()+it } else account.nextRenewalDay),
            publicGroupReceiverRenewalDays=if(day==null) state.publicGroupReceiverRenewalDays-origin else state.publicGroupReceiverRenewalDays+(origin to day))
    }

    internal suspend fun connectHostingApi(origin:String,previousToken:String,token:String,expiry:Long?)=change { state ->
        val account=state.invitationHosting?.takeIf { it.origin==origin && it.token==previousToken }
            ?: error("Аккаунт изменился")
        val now=System.currentTimeMillis()
        state.copy(invitationHosting=account.copy(token=token,apiRejected=false,lastExpiryCheck=now,lastExpiryAttempt=now),
            publicGroupReceiverRenewalDays=if(expiry==null) state.publicGroupReceiverRenewalDays-origin
                else state.publicGroupReceiverRenewalDays+(origin to expiry))
    }

    internal suspend fun saveContactHostingRenewal(origin:String,day:Long?)=change { state ->
        require(state.publicContactOrigin==groupJoinOrigin(origin) && app.submarine.net.pythonAnywherePanel(origin)!=null)
        val dates=state.publicGroupReceiverRenewalDays
        state.copy(publicGroupReceiverRenewalDays=if(day==null) dates-origin else dates+(origin to day))
    }

    internal suspend fun savePublicContactLink(link:PublicGroupLink)=change { state ->
        val remaining=state.publicContactLinks.filterNot { it.url==link.url }
        require(remaining.size<100) { "Достигнут предел сохранённых ссылок" }
        state.copy(publicContactLinks=remaining.map {
            if(!link.creating && !link.revoked && !it.revoked && !it.creating)
                it.copy(revoked=true,reviewUntil=System.currentTimeMillis()/1000+30*24*3600) else it
        }+link)
    }

    internal suspend fun discardPublicContactDraft(url:String)=change { state ->
        state.copy(publicContactLinks=state.publicContactLinks.filterNot { it.url==url && it.creating })
    }

    internal suspend fun queuePublicContactJoin(join:OutgoingGroupJoin)=change { state ->
        val contact=join.descriptor.admin.fingerprint
        require(join.descriptor.contact && contact!=identity.id)
        val existing=state.peers.firstOrNull { it.id==contact }
        if(existing==null) withPeer(state,join.descriptor.admin,"")
        else require(existing.signingKey==join.descriptor.admin.signingKey &&
            app.submarine.net.verifyCloudInvitation(join.descriptor.admin)) { "Ключ контакта не совпадает" }
        if(state.outgoingContactJoins.any { !it.declined && it.descriptor.admin.fingerprint==contact }) return@change state
        require(state.outgoingContactJoins.count { !it.declined }<20) { "Слишком много ожидающих заявок" }
        state.copy(outgoingContactJoins=state.outgoingContactJoins.filterNot {
            it.descriptor.admin.fingerprint==contact
        }.takeLast(49)+join)
    }

    internal suspend fun updatePublicContactJoin(request:String,approved:Boolean=false,declined:Boolean=false)=change { state ->
        val join=state.outgoingContactJoins.firstOrNull { it.request==request } ?: return@change state
        val next=state.copy(outgoingContactJoins=state.outgoingContactJoins.mapNotNull {
            if(it.request!=request) it else if(approved) null else it.copy(submitted=true,declined=declined)
        })
        if(approved) mergeApprovedContact(next,join.descriptor.admin) else next
    }

    internal suspend fun saveInvitationReviews(url:String,reviews:List<GroupJoinReview>)=change { state ->
        val decisions=state.invitationDecisions.filter { it.review.url==url }
        val terminal=decisions.filter { it.refused }.mapTo(hashSetOf()) { it.review.request }
        val queued=decisions.filterNot { it.refused }.map { it.review }
        val visible=(queued+reviews).filterNot { it.request in terminal }.distinctBy { it.request }
        val cache=if(visible.isEmpty()) state.invitationReviews-url else state.invitationReviews+(url to visible)
        state.copy(invitationReviews=cache)
    }

    internal suspend fun queueInvitationDecision(choice:InvitationDecision,automatic:Boolean=false)=change { state ->
        val (url,_,guest)=choice.review
        val group=choice.group
        require(choice.review in state.invitationReviews[url].orEmpty())
        require(guest.fingerprint!=identity.id && app.submarine.net.verifyCloudInvitation(guest))
        if(group==null) {
            require(state.publicContactLinks.any { it.url==url })
            if(choice.approved) mergeApprovedContact(state,guest)
        } else {
            require(state.publicGroupLinks.any { it.group==group && it.url==url })
            val stored=publicGroupForDecision(state,group)
            if(choice.approved) validateGroupApproval(state,stored,guest)
        }
        val existing=state.invitationDecisions.firstOrNull { it.review==choice.review }
        require(existing==null || existing.approved==choice.approved) { "Решение по заявке уже отправляется" }
        if(existing!=null) state else {
            val active=state.invitationDecisions.filterNot { it.refused }
            require(active.size<100)
            val links=if(automatic) {
                val link=state.publicContactLinks.firstOrNull { it.url==url } ?: error("Ссылка отсутствует")
                require(group==null && choice.approved && link.autoApprove && link.expires!=null &&
                    link.autoAccepted<8 && link.active(System.currentTimeMillis()/1000))
                state.publicContactLinks.map { if(it.url==url) it.copy(autoAccepted=it.autoAccepted+1) else it }
            } else state.publicContactLinks
            state.copy(invitationDecisions=active+state.invitationDecisions.filter { it.refused }.takeLast(100)+choice,
                publicContactLinks=links)
        }
    }

    // Persist scheduling separately so older VaultState decoders still work.
    private val decisionScheduleLock=Mutex()
    internal suspend fun dueDecisions(choices:List<InvitationDecision>,now:Long):List<InvitationDecision> =
        withContext(Dispatchers.IO) {
            decisionScheduleLock.withLock {
                if(choices.isEmpty()) return@withLock emptyList()
                val name="decision-schedule-${identity.id}"
                val previous=if(files.exists(name)) codec.decodeFromString<Map<String,Long>>(files.read(name).decodeToString()) else emptyMap()
                val active=state.value.invitationDecisions.filterNot { it.refused }.mapTo(hashSetOf()) { it.review.request }
                val schedule=previous.filterKeys(active::contains).toMutableMap()
                val batch=decisionBatch(choices.filter { it.review.request in active },schedule,now)
                for(choice in batch) schedule[choice.review.request]=now+30
                if(schedule!=previous) files.write(name,codec.encodeToString(schedule).encodeToByteArray())
                batch
            }
        }

    internal suspend fun refuseInvitationDecision(choice:InvitationDecision)=change { state ->
        val decisions=state.invitationDecisions
        if(choice !in decisions) return@change state
        val terminal=decisions.filter { it.refused && it!=choice }+choice.copy(refused=true)
        val url=choice.review.url
        val left=state.invitationReviews[url].orEmpty().filterNot { it.request==choice.review.request }
        state.copy(invitationDecisions=decisions.filterNot { it==choice || it.refused }+terminal.takeLast(100),
            invitationReviews=if(left.isEmpty()) state.invitationReviews-url else state.invitationReviews+(url to left))
    }

    internal suspend fun finishInvitationDecision(choice:InvitationDecision)=change { state ->
        if(choice !in state.invitationDecisions) return@change state
        val (url,request,guest)=choice.review
        val remaining=state.invitationReviews[url].orEmpty().filterNot { it.request==request }
        val cache=if(remaining.isEmpty()) state.invitationReviews-url else state.invitationReviews+(url to remaining)
        val next=state.copy(invitationDecisions=state.invitationDecisions-choice,invitationReviews=cache)
        when {
            !choice.approved -> next
            choice.group!=null -> approvePublicGroupJoin(next,choice.group,guest)
            else -> mergeApprovedContact(next,guest)
        }
    }

    internal suspend fun discardPublicGroupLinkDraft(url:String)=change { state ->
        state.copy(publicGroupLinks=state.publicGroupLinks.filterNot { it.url==url && it.creating })
    }

    internal suspend fun queuePublicGroupJoin(join:OutgoingGroupJoin)=change { state ->
        val invite=join.descriptor
        val admin=invite.admin.fingerprint
        val existing=state.groups.firstOrNull { it.id==invite.group }
        require(admin!=identity.id && (existing==null || existing.admin==admin)) { "Группа не соответствует приглашению" }
        require(existing==null || existing.closed || existing.invited) { "Вы уже в группе" }
        if(state.outgoingGroupJoins.any { !it.declined && it.descriptor.group==invite.group }) return@change state
        require(state.outgoingGroupJoins.count { !it.declined }<20) { "Слишком много ожидающих заявок" }
        val waiting=(existing ?: SubGroup(invite.group,admin,invite.title,setOf(admin))).copy(
            invited=true,closed=false,members=setOf(admin),relayAccepted=true,relayBroker=null,relayRequest=null,
            scopedInvitationKeys=mapOf(admin to invite.admin)
        )
        putGroup(state,waiting).copy(outgoingGroupJoins=state.outgoingGroupJoins.filterNot {
            it.descriptor.group==invite.group
        }.takeLast(49)+join)
    }

    internal suspend fun updatePublicGroupJoin(request:String,declined:Boolean=false,completed:Boolean=false)=change { state ->
        val join=state.outgoingGroupJoins.firstOrNull { it.request==request } ?: return@change state
        val group=state.groups.firstOrNull { it.id==join.descriptor.group }
        val updated=if(declined && group!=null && group.invited &&
            group.admin==join.descriptor.admin.fingerprint) putGroup(state,group.copy(closed=true)) else state
        updated.copy(outgoingGroupJoins=updated.outgoingGroupJoins.mapNotNull {
            if(it.request!=request) it else if(completed) null else it.copy(submitted=true,declined=declined)
        })
    }

    private fun publicGroupForDecision(state:VaultState,id:String):SubGroup {
        val group=state.groups.firstOrNull { it.id==id } ?: error("Группа закрыта")
        require(group.admin==identity.id && !group.closed && !group.invited) { "Заявки принимает администратор группы" }
        return group
    }

    private fun reservedApprovalGuests(state:VaultState,group:String):Set<String> =
        state.invitationDecisions.asSequence().filter { it.group==group && it.approved && !it.refused }
            .map { it.review.guest.fingerprint }.toSet()

    private fun validateGroupApproval(state:VaultState,group:SubGroup,guest:Invitation) {
        require(state.diskUrl.isNotEmpty()) { "Подключите Яндекс Диск для обмена с новым участником" }
        val seats=group.members+group.pending+reservedApprovalGuests(state,group.id)
        require(guest.fingerprint in group.members || (seats+guest.fingerprint).size<=GROUP_SIZE_LIMIT) {
            "В группе больше нет свободных мест"
        }
    }

    internal fun canSubmitGroupDecision(choice:InvitationDecision):Boolean {
        val groupId=choice.group ?: return true
        if(!choice.approved) return true
        val state=state.value
        val group=state.groups.find { it.id==groupId } ?: return false
        if(group.closed || group.invited || group.admin!=identity.id || state.diskUrl.isEmpty()) return false
        val occupied=group.members+group.pending
        val permitted=reservedApprovalGuests(state,groupId).filterNot(occupied::contains)
            .take((GROUP_SIZE_LIMIT-occupied.size).coerceAtLeast(0))
        return choice.review.guest.fingerprint in occupied || choice.review.guest.fingerprint in permitted
    }

    private fun approvePublicGroupJoin(state:VaultState,id:String,guest:Invitation):VaultState {
        val group=publicGroupForDecision(state,id)
        if(guest.fingerprint in group.members) return state
        require(group.members.size<GROUP_SIZE_LIMIT) { "В группе больше нет свободных мест" }
        val scoped=group.copy(pending=group.pending+guest.fingerprint,
            scopedInvitationKeys=group.scopedInvitationKeys+(guest.fingerprint to guest))
        return adminAction(putGroup(state,scoped),scoped,guest.fingerprint,
            GroupWire("join",id,version=group.version+1))
    }

    internal suspend fun proposeGroupInvite(id:String,targets:Set<String>)=change { state ->
        val group=state.groups.first { it.id==id }
        require(identity.id in group.members && group.admin!=identity.id && !group.closed && !group.invited)
        val pending=group.invitationProposals.filter { it.proposer==identity.id && it.status==GroupProposalStatus.WAITING }
        val eligible=targets-group.members-group.pending-pending.map { it.target }.toSet()
        require(eligible.size+pending.size<=10 && state.peers.count { it.id in eligible }==eligible.size)
        eligible.fold(state) { current,target ->
            val contact=current.peers.first { it.id==target }
            val relayAvailable=current.diskUrl.isNotEmpty() && contact.hasGroupDiskKeys() && hasGroupLink(current,group,group.admin)
            val request=GroupInvitationProposal(newId(),identity.id,target,contact.displayName.take(32),
                updatedAt=System.currentTimeMillis(),relayAvailable=relayAvailable)
            val latest=current.groups.first { it.id==id }
            groupSend(putGroupProposal(current,latest,request),latest.admin,
                GroupWire("inviteSuggest",id,request.name,members=setOf(target),author=request.id,
                    version=if(relayAvailable) 1 else 0))
        }
    }

    internal suspend fun withdrawGroupInviteProposal(id:String,requestId:String)=change { state ->
        val group=state.groups.first { it.id==id }
        val request=group.invitationProposals.first { it.id==requestId }
        require(request.proposer==identity.id && request.status==GroupProposalStatus.WAITING &&
            identity.id in group.members && group.admin!=identity.id && !group.closed && !group.invited)
        val updated=putGroupProposal(state,group,request.copy(status=GroupProposalStatus.WITHDRAWN,updatedAt=System.currentTimeMillis()))
        if(state.canNotifyGroupLeave(group,identity.id))
            groupSend(updated,group.admin,GroupWire("inviteWithdraw",id,members=setOf(request.target),author=request.id))
        else updated
    }

    internal suspend fun decideGroupInviteProposal(id:String,requestId:String,approve:Boolean)=change { state ->
        val group=state.groups.first { it.id==id }
        val request=group.invitationProposals.first { it.id==requestId }
        require(group.admin==identity.id && !group.closed && !group.invited && request.proposer in group.members &&
            request.status==GroupProposalStatus.WAITING)
        if(!approve) return@change publishGroupProposal(state,group,request,GroupProposalStatus.REJECTED)
        require(request.target !in group.members && request.target !in group.pending)
        require((group.members+group.pending+reservedApprovalGuests(state,id)+request.target).size<=GROUP_SIZE_LIMIT)
        if(state.peers.none { it.id==request.target }) {
            require(request.relayAvailable) { context.getString(app.submarine.R.string.group_relay_needs_disk) }
            val relayVersion=group.version+1
            val updated=group.copy(pending=group.pending+request.target,version=relayVersion)
            val relay=request.copy(relayVersion=relayVersion)
            val waiting=publishGroupProposal(state,updated,relay,GroupProposalStatus.SENT)
            return@change sendGroupInvitationGrant(waiting,updated,relay,relayVersion)
        }
        val updated=group.copy(pending=group.pending+request.target)
        val waiting=publishGroupProposal(state,updated,request,GroupProposalStatus.SENT)
        sendGroupInvitations(waiting,updated,setOf(request.target))
    }

    private fun sendGroupInvitationGrant(
        state:VaultState,group:SubGroup,request:GroupInvitationProposal,revision:Long,revoked:Boolean=false
    ):VaultState {
        require(state.diskUrl.isNotEmpty() && hasGroupLink(state,group,request.proposer)) {
            context.getString(app.submarine.R.string.group_relay_needs_disk)
        }
        val grant=GroupInvitationGrant(group.id,group.title,request.id,request.proposer,request.target,
            revision,System.currentTimeMillis()+GROUP_RELAY_GRANT_MS,cloudCrypto.invitation(state.name,state.diskUrl),revoked)
        val signed=grant.copy(signature=Base64.encodeToString(identity.sign(grant.signedBytes()),Base64.NO_WRAP))
        return groupSend(state,request.proposer,GroupWire("inviteGrant",group.id,value=codec.encodeToString(signed)))
    }

    private fun answerGroupInvitationGrant(state:VaultState,group:SubGroup,accept:Boolean):VaultState {
        require(group.invited && !group.closed && !group.relayAccepted && group.relayExpiresAt>=System.currentTimeMillis())
        val broker=checkNotNull(group.relayBroker)
        val request=checkNotNull(group.relayRequest)
        require(state.diskUrl.isNotEmpty() && state.peers.any { it.id==broker && it.hasGroupDiskKeys() }) {
            context.getString(app.submarine.R.string.group_relay_needs_disk)
        }
        val answer=GroupInvitationAnswer(group.id,request,broker,group.admin,group.invitationVersion,
            cloudCrypto.invitation(state.name,state.diskUrl),accept)
        val signed=answer.copy(signature=Base64.encodeToString(identity.sign(answer.signedBytes()),Base64.NO_WRAP))
        val updated=putGroup(state,group.copy(relayAccepted=accept,closed=!accept))
        return groupSend(updated,broker,GroupWire("inviteRelayAnswer",group.id,value=codec.encodeToString(signed)))
    }

    private fun receiveGroupInvitationRelay(state:VaultState,peer:String,wire:GroupWire):VaultState {
        val group=state.groups.find { it.id==wire.group }
        if(wire.op=="inviteGrant" || wire.op=="inviteRelay") {
            val grant=runCatching { codec.decodeFromString(GroupInvitationGrant.serializer(),wire.value) }.getOrNull() ?: return state
            val now=System.currentTimeMillis()
            val admin=grant.admin.fingerprint
            if(grant.group!=wire.group || !validId(grant.request) || grant.title.length !in 1..64 ||
                !grant.broker.isAccountFingerprint() || !grant.guest.isAccountFingerprint() ||
                setOf(grant.broker,grant.guest,admin).size!=3 || grant.revision !in 1 until Long.MAX_VALUE-1 ||
                grant.expiresAt !in now..(now+GROUP_RELAY_GRANT_MS+300_000) || grant.admin.version!=2 ||
                !app.submarine.net.verifyInvitationIdentitySignature(grant.admin,grant.signedBytes(),grant.signature)) return state
            if(wire.op=="inviteGrant") {
                if(group==null || group.closed || group.invited || identity.id!=grant.broker ||
                    peer!=admin || group.admin!=admin || identity.id !in group.members) return state
                val request=group.invitationProposals.find { it.id==grant.request && it.target==grant.guest &&
                    it.proposer==identity.id && it.status!=GroupProposalStatus.REJECTED } ?: return state
                if(state.peers.none { it.id==request.target && it.hasGroupDiskKeys() }) return state
                // A late offer after a revocation decision still carries its signed revision to the guest.
                return groupSend(state,grant.guest,wire.copy(op="inviteRelay"))
            }
            if(peer!=grant.broker || grant.guest!=identity.id || state.peers.none { it.id==peer && it.hasGroupDiskKeys() }) return state
            if(group!=null) {
                if(group.admin!=admin || group.version>grant.revision || !group.invited && !group.closed) return state
                if(group.version==grant.revision && !grant.revoked) {
                    if(!group.invited || group.closed || group.relayAccepted ||
                        group.relayRequest!=grant.request || group.relayExpiresAt>=grant.expiresAt) return state
                    return putGroup(state,group.copy(relayExpiresAt=grant.expiresAt))
                }
            }
            val invited=group ?: SubGroup(wire.group,admin,grant.title,setOf(admin),invited=true)
            return putGroup(state,invited.copy(title=grant.title,invited=true,version=grant.revision,invitationVersion=grant.revision,
                closed=grant.revoked,relayAccepted=false,relayBroker=grant.broker,relayRequest=grant.request,
                relayExpiresAt=grant.expiresAt,scopedInvitationKeys=if(grant.revoked) emptyMap() else mapOf(admin to grant.admin)))
        }
        val answer=runCatching { codec.decodeFromString(GroupInvitationAnswer.serializer(),wire.value) }.getOrNull() ?: return state
        if(group==null || group.closed || group.invited || answer.group!=wire.group || answer.admin!=group.admin ||
            answer.broker !in group.members || answer.guest.fingerprint in group.members ||
            answer.revision !in 1 until Long.MAX_VALUE-1 || answer.guest.version!=2 ||
            !app.submarine.net.verifyInvitationIdentitySignature(answer.guest,answer.signedBytes(),answer.signature)) return state
        val request=group.invitationProposals.find { it.id==answer.request && it.proposer==answer.broker &&
            it.target==answer.guest.fingerprint } ?: return state
        if(wire.op=="inviteRelayAnswer") {
            if(identity.id!=answer.broker || peer!=request.target ||
                request.status !in setOf(GroupProposalStatus.WAITING,GroupProposalStatus.SENT)) return state
            return groupSend(state,group.admin,wire.copy(op="inviteGrantAnswer"))
        }
        if(group.admin!=identity.id || peer!=request.proposer || request.status!=GroupProposalStatus.SENT ||
            request.target !in group.pending || request.relayVersion!=answer.revision ||
            System.currentTimeMillis()-request.updatedAt !in 0..GROUP_RELAY_GRANT_MS ||
            answer.revision<(group.revokedInvitations[request.target] ?: 0L)) return state
        if(!answer.accepted) return adminAction(state,group,request.target,GroupWire("declineInvite",group.id,version=answer.revision))
        val scoped=group.copy(scopedInvitationKeys=group.scopedInvitationKeys+(request.target to answer.guest))
        return adminAction(putGroup(state,scoped),scoped,request.target,GroupWire("join",group.id,version=answer.revision))
    }

    private fun putGroupProposal(state:VaultState,group:SubGroup,request:GroupInvitationProposal):VaultState {
        val proposals=group.invitationProposals.filterNot { it.id==request.id }+request
        val active=proposals.filter { it.status==GroupProposalStatus.WAITING || it.status==GroupProposalStatus.SENT }
        val resolved=proposals.filterNot { it in active }.takeLast(100)
        return putGroup(state,group.copy(invitationProposals=resolved+active))
    }

    private fun publishGroupProposal(state:VaultState,group:SubGroup,request:GroupInvitationProposal,status:GroupProposalStatus):VaultState {
        val updated=putGroupProposal(state,group,request.copy(status=status,updatedAt=System.currentTimeMillis()))
        if(state.peers.none { it.id==request.proposer } && group.scopedInvitationPeer(identity.id,request.proposer)==null) return updated
        return groupSend(updated,request.proposer,GroupWire("inviteDecision",group.id,status.name,
            members=setOf(request.target),author=request.id))
    }

    private fun updateSentGroupProposals(state:VaultState,groupId:String,target:String,status:GroupProposalStatus):VaultState {
        val group=state.groups.first { it.id==groupId }
        return group.invitationProposals.filter { it.target==target && it.status==GroupProposalStatus.SENT }
            .fold(state) { current,request ->
                publishGroupProposal(current,current.groups.first { it.id==groupId },request,status)
            }
    }

    private fun receiveGroupProposal(state:VaultState,group:SubGroup,peer:String,wire:GroupWire):VaultState {
        val target=wire.members.singleOrNull()?.takeIf { it.matches(Regex("[a-f0-9]{64}")) } ?: return state
        if(group.invited || identity.id !in group.members || peer !in group.members || !validId(wire.author)) return state
        val previous=group.invitationProposals.firstOrNull { it.id==wire.author }
        if(wire.op=="inviteDecision") {
            if(peer!=group.admin || previous==null || previous.proposer!=identity.id || previous.target!=target) return state
            val status=GroupProposalStatus.entries.firstOrNull { it.name==wire.value } ?: return state
            val allowed=when(previous.status) {
                GroupProposalStatus.WAITING,GroupProposalStatus.WITHDRAWN ->
                    status !in setOf(GroupProposalStatus.WAITING,GroupProposalStatus.WITHDRAWN)
                GroupProposalStatus.SENT -> status in setOf(GroupProposalStatus.ACCEPTED,GroupProposalStatus.DECLINED,GroupProposalStatus.REVOKED)
                else -> false
            }
            return if(allowed) putGroupProposal(state,group,previous.copy(status=status,updatedAt=System.currentTimeMillis())) else state
        }
        if(group.admin!=identity.id || group.admin==peer || target==peer) return state
        val now=System.currentTimeMillis()
        if(wire.op=="inviteWithdraw") {
            if(previous!=null && (previous.proposer!=peer || previous.target!=target || previous.status!=GroupProposalStatus.WAITING)) return state
            val request=previous ?: GroupInvitationProposal(wire.author,peer,target,target.take(8),updatedAt=now)
            return putGroupProposal(state,group,request.copy(status=GroupProposalStatus.WITHDRAWN,updatedAt=now))
        }
        if(previous!=null || wire.value.length !in 1..32) return state
        val open=group.invitationProposals.filter { it.status==GroupProposalStatus.WAITING }
        val request=GroupInvitationProposal(wire.author,peer,target,wire.value,updatedAt=now,relayAvailable=wire.version==1L)
        if(target in group.members || target in group.pending || open.any { it.target==target } ||
            open.size>=30 || open.count { it.proposer==peer }>=10) {
            return publishGroupProposal(state,group,request,GroupProposalStatus.REJECTED)
        }
        return putGroupProposal(state,group,request)
    }

    private fun sendGroupInvitations(state:VaultState,group:SubGroup,targets:Set<String>):VaultState =
        targets.fold(state) { current,to ->
            val queued=groupSend(current,to,GroupWire("invite",group.id,group.title,version=group.version))
            append(queued,Event(chatId=to,origin=identity.id,kind=Kind.MESSAGE,timestamp=queued.nextMessageTime(to),
                text="Приглашение в группу · " + group.title + "\nsubmarine://group/" + group.id))
        }

    internal suspend fun resendGroupInvitation(id:String,target:String,published:Set<String>)=change { state ->
        val group=state.groups.first { it.id==id }
        require(group.admin==identity.id && !group.closed && target in group.pending)
        val relay=group.invitationProposals.firstOrNull { it.target==target && it.relayVersion>0 && it.status==GroupProposalStatus.SENT }
        if(relay!=null) {
            val version=if(System.currentTimeMillis()-relay.updatedAt>GROUP_RELAY_GRANT_MS) group.version+1 else relay.relayVersion
            val renewed=relay.copy(relayVersion=version,updatedAt=System.currentTimeMillis())
            val updated=group.copy(version=maxOf(group.version,version))
            return@change sendGroupInvitationGrant(putGroupProposal(state,updated,renewed),updated,renewed,version)
        }
        require(state.peers.any { it.id==target })
        val latest=state.events.lastOrNull { event -> event.chatId==target && event.isGroupWire("invite") &&
            codec.decodeFromString<GroupWire>(event.text).group==id }
        if(latest!=null && latest.id in state.outbox && latest.id !in published) state
        else sendGroupInvitations(state,group,setOf(target))
    }

    internal suspend fun revokeGroupInvitation(id:String,target:String)=change { state ->
        val group=state.groups.first { it.id==id }
        require(group.admin==identity.id && !group.closed)
        if(target !in group.pending) return@change state
        val revision=group.version+1
        val updated=group.copy(version=revision,pending=group.pending-target,
            revokedInvitations=group.revokedInvitations+(target to revision))
        val relay=group.invitationProposals.firstOrNull { it.target==target && it.relayVersion>0 && it.status==GroupProposalStatus.SENT }
        val local=putGroup(state,updated)
        val revoked=when {
            relay!=null && state.diskUrl.isNotEmpty() && hasGroupLink(state,group,relay.proposer) ->
                sendGroupInvitationGrant(local,updated,relay,revision,revoked=true)
            relay==null && state.peers.any { it.id==target } ->
                groupSend(local,target,GroupWire("revokeInvite",id,group.title,version=revision))
            else -> local
        }
        updateSentGroupProposals(revoked,id,target,GroupProposalStatus.REVOKED)
    }

    suspend fun groupAction(id:String,op:String,value:String="",target:String="")=change { s -> groupActionState(s,id,op,value,target) }

    private fun groupActionState(s:VaultState,id:String,op:String,value:String,target:String):VaultState = run {
        val g=s.groups.first { it.id==id }; check(!g.closed)
        if(op=="join" && (!g.invited || s.groupJoinRequested(g,identity.id))) return@run s
        if(op=="join" && g.relayBroker!=null) return@run answerGroupInvitationGrant(s,g,true)
        if(op=="leave" && identity.id!=g.admin && !s.canNotifyGroupLeave(g,identity.id)) {
            val cancelled=s.events.asSequence().filter { it.kind==Kind.GROUP && it.id in s.outbox }
                .filter { codec.decodeFromString<GroupWire>(it.text).group==id }.map { it.id }.toSet()
            return@run putGroup(s.copy(outbox=s.outbox-cancelled),g.copy(closed=true,members=g.members-identity.id))
        }
        require(op!="editLine" || g.lines.none { it.id==target && it.attachment?.isVideoCircle==true })
        val w=GroupWire(op,id,if(op=="say" || op=="editLine") s.snapshotMessage(value) else value,
            version=if(op=="join") g.invitationVersion else 0,author=target)
        if(op=="say") return@run enqueueGroupMessage(s,g,w,null)
        if(op=="react" && directGroupReady(s,g) && target in g.directLines) {
            require(value in reactionChoices && g.lines.any { it.id==target })
            val selected=toggleReaction(g.reactions[target]?.get(identity.id),value)
            val revision=maxOf(System.currentTimeMillis(),(g.directReactionVersions["$target/${identity.id}"] ?: 0L)+1)
            val packet=GroupWire("meshReaction",g.id,value=selected,members=setOf(requireNotNull(g.deliveryRoster).version.toString()),
                version=revision,author=target)
            return@run (g.members-identity.id).fold(applyDirectGroupReaction(s,g,identity.id,packet)) { next,peer ->
                groupSend(next,peer,packet)
            }
        }
        if(identity.id==g.admin) adminAction(s,g,identity.id,w) else {
            require(op in setOf("join","leave","say","react","editLine","removeLine","pin"))
            val optimistic=if(op=="react") {
                require(value in reactionChoices && g.lines.any { it.id==target })
                val old=g.reactions[target].orEmpty()
                val choice=toggleReaction(old[identity.id],value)
                val reactions=if(choice.isEmpty()) old-identity.id else old+(identity.id to choice)
                putGroup(s,g.copy(reactions=g.reactions+(target to reactions),
                    pendingReactions=g.pendingReactions+(target to (g.pendingReactions[target].orEmpty()+choice).takeLast(100))))
            } else s
            groupSend(optimistic,g.admin,w)
        }
    }

    internal suspend fun respondToGroupInvitation(admin:String,groupId:String,accept:Boolean,messageId:String?=null) = change { state ->
        val invite=if(messageId!=null) {
            messages(state,admin,identity.id).firstOrNull { it.base.id==messageId }
                ?.let { state.pendingGroupInvitation(it,identity.id) }
        } else state.groups.firstOrNull {
            it.id==groupId && it.admin==admin && it.invited && !it.closed && !state.groupJoinRequested(it,identity.id)
        }
        require(invite?.id==groupId && invite.admin==admin)
        if(!accept && (if(invite.relayBroker!=null) invite.relayExpiresAt<System.currentTimeMillis() ||
                state.diskUrl.isEmpty() || state.peers.none { it.id==invite.relayBroker && it.hasGroupDiskKeys() }
            else state.peers.none { it.id==admin } && invite.scopedInvitationPeer(identity.id,admin)==null)) {
            return@change putGroup(state,invite.copy(closed=true))
        }
        if(invite.relayBroker!=null) return@change answerGroupInvitationGrant(state,invite,accept)
        val updated=groupSend(state,admin,GroupWire(if(accept) "join" else "declineInvite",groupId,version=invite.invitationVersion))
        if(accept) updated else putGroup(updated,invite.copy(closed=true))
    }
    suspend fun removeGroupLines(id:String,ids:Set<String>,everyone:Boolean=true)=change { s ->
        val g=s.groups.first { it.id==id }
        require(!g.closed && identity.id in g.members)
        if(!everyone) putGroup(s,g.copy(hiddenLines=g.hiddenLines+ids))
        else {
            val targets=g.lines.filter { it.id in ids }
            require(targets.all { it.author==identity.id })
            val requested=targets.mapTo(hashSetOf()) { it.id }
            val hidden=g.copy(hiddenLines=g.hiddenLines+requested,pendingRemovals=g.pendingRemovals+requested)
            queueGroupRemovals(putGroup(s,hidden),hidden)
        }
    }

    private fun queueGroupRemovals(state:VaultState,group:SubGroup):VaultState {
        if(group.pendingRemovals.isEmpty() || group.closed || group.invited || identity.id !in group.members) return state
        var result=state
        for(id in group.pendingRemovals) {
            val current=result.groups.first { it.id==group.id }
            if(current.lines.none { it.id==id && it.author==identity.id }) {
                result=putGroup(result,current.copy(pendingRemovals=current.pendingRemovals-id))
                continue
            }
            if(current.admin!=identity.id && (id in current.pendingLineIds ||
                    result.peers.none { it.id==current.admin } && current.scopedInvitationPeer(identity.id,current.admin)==null)) continue
            val wire=GroupWire("removeLine",group.id,author=id)
            result=if(current.admin==identity.id) adminAction(result,current,identity.id,wire) else {
                try { groupSend(result,current.admin,wire) } catch(_:IllegalArgumentException) { continue }
            }
            val updated=result.groups.first { it.id==group.id }
            result=putGroup(result,updated.copy(pendingRemovals=updated.pendingRemovals-id))
        }
        return result
    }
    private val composingTransfers=java.util.concurrent.atomic.AtomicInteger()
    internal val preparingOutgoing:Boolean get()=composingTransfers.get()>0
    private suspend fun preparingSend(block:suspend ()->Unit) {
        composingTransfers.incrementAndGet()
        try { block() } finally { composingTransfers.decrementAndGet() }
    }

    suspend fun sendGroup(id:String,text:String,attachments:List<Attachment>,replyTo:String?=null,shareReceipt:String?=null,radiogram:Boolean=false,publicFileLink:Boolean=false) = preparingSend {
        require(attachments.size<=10)
        val resolved=state.value.snapshotMessage(text)
        require(!radiogram || attachments.isEmpty() && resolved.isNotBlank())
        val message=if(radiogram) RADIOGRAM_PREFIX+resolved else resolved
        val outgoing=if(attachments.isEmpty() && !radiogram) listOfNotNull(linkAttachment(message)) else attachments
        val plans=photoPlans(attachments)
        val album=if(attachments.count { it.isAlbumPhoto() }>1) newId() else null
        val committed=changeShared(shareReceipt) { state ->
        val group=state.groups.first { it.id==id }
        require(!group.closed && identity.id in group.members && message.length<=3000 && (message.isNotBlank() || attachments.isNotEmpty()))
        // A public file operation can finish uploading while the group preference changes.
        if(publicFileLink && group.noAdminRelay) {
            error(context.getString(app.submarine.R.string.group_no_admin_relay_public_file))
        }
        val parts:List<Attachment?> = outgoing.ifEmpty { listOf(null) }
        parts.foldIndexed(state) { index,current,file ->
            val membership=if(album!=null && file.isAlbumPhoto()) setOf(GroupAlbumPart(album,index,plans?.get(index).orEmpty()).wireToken()) else emptySet()
            val packet=GroupWire("say",id,if(index==0) message else "",members=membership,author=if(index==0) replyTo.orEmpty() else "")
            enqueueGroupMessage(current,current.groups.first { it.id==id },packet,file)
        }
        }
        if(committed) attachmentCache.recordGifSend(attachments)
    }
    private fun adminAction(s:VaultState,g:SubGroup,actor:String,w:GroupWire,file:Attachment?=null,lineId:String?=null,
        sentAt:Long?=null):VaultState {
        if(g.closed) return s
        if(w.op=="albumCancel") {
            val cancellation=AlbumCancellation.parse(w.value) ?: return s
            if(actor !in g.members || file!=null || w.line!=null) return s
            val updated=g.cancelPhoto(actor,cancellation)
            if(updated===g) return s
            val recipients=(g.members-identity.id-actor).filter { hasGroupLink(s,g,it) }
            return broadcastGroupEvent(putGroup(s,updated),recipients,w.copy(author=actor))
        }
        if(w.op=="declineInvite") {
            if(actor !in g.pending || w.version<(g.revokedInvitations[actor] ?: 0L)) return s
            return updateSentGroupProposals(putGroup(s,g.copy(pending=g.pending-actor)),g.id,actor,GroupProposalStatus.DECLINED)
        }
        if(w.op=="contactAsk" || w.op=="contactAccept" || w.op=="contactDecline") {
            val target=w.author
            if (actor !in g.members || target !in g.members || target == actor) return s
            if(w.op=="contactDecline") {
                if(w.value.isNotEmpty()) return s
            } else if(runCatching { parseInvitation(w.value).fingerprint }.getOrNull()!=actor) return s
            if(target==identity.id) return receiveGroupContactForSelf(s,g,actor,w)
            if (s.peers.none { it.id == target } && g.scopedInvitationPeer(identity.id,target) == null) return s
            return groupSend(s,target,w.copy(author=actor))
        }
        var next=g
        val v=g.version+1
        var event=w.copy(version=v)
        val recipients=when(w.op) {
            "join" -> { if(actor !in g.pending || w.version<(g.revokedInvitations[actor] ?: 0L)) return s; next=g.copy(pending=g.pending-actor,members=g.members+actor); event=groupRoster(s,next,v); next.members }
            "leave","kick" -> {
                val who=if(w.op=="kick") {if(actor!=g.admin) return s; w.value} else actor
                if(who==g.admin || who !in g.members) return s
                next=g.copy(members=g.members-who); event=groupRoster(s,next,v); g.members
            }
            "delete" -> { if(actor!=g.admin) return s; next=g.copy(closed=true,lines=emptyList(),reactions=emptyMap()); g.members+g.pending }
            "avatar" -> { if(actor!=g.admin) return s
                next=g.copy(avatar=file,avatarVersion=v); g.members
            }
            "wallpaper" -> {
                if(actor!=g.admin) return s
                next=g.copy(wallpaper=file,wallpaperVersion=v); g.members
            }
            "status" -> {
                if(actor!=g.admin || w.value.length>80) return s
                next=g.copy(status=w.value,statusVersion=v); g.members
            }
            "say" -> {
                if(actor !in g.members || (w.value.isBlank() && file==null) || w.value.length>3000) return s
                val speaker=if(actor==identity.id) s.name else s.peers.find { it.id==actor }?.name
                    ?: g.scopedInvitationKeys[actor]?.name ?: g.memberNames[actor] ?: actor.take(8)
                val now=System.currentTimeMillis()
                val time=sentAt?.coerceIn(1,now+60_000L) ?: nextGroupLineTime(g,now)
                val existing=lineId?.let { id -> g.lines.firstOrNull { it.id==id } }
                if(existing!=null && existing.author!=actor) return s
                val line=GroupLine(lineId ?: newId(),actor,speaker,w.value,time,file,album=w.albumPart(file))
                val original=g.lines.find {it.id==w.author && !it.system}
                val reference=original?.let {ReplyReference(it.id,it.author,radiogramPreview(it.text).take(500),it.attachment?.name.orEmpty())}
                event=GroupWire("line",g.id,value=reference?.let {codec.encodeToString(it)}.orEmpty(),line=line,version=v,author=w.author); next=g.copy(replies=if(reference==null) g.replies else g.replies+(line.id to reference),lines=if(existing==null) (g.lines+line).sortedWith(groupLineOrder) else g.lines,forwardedLines=if(w.author=="forwarded") g.forwardedLines+line.id else g.forwardedLines)
                w.relayRecipients()?.intersect(g.members) ?: g.members
            }
            "pin" -> {
                val active=w.value.toBooleanStrictOrNull() ?: return s
                if(actor !in g.members || g.lines.none { it.id==w.author && !it.system }) return s
                next=g.copy(pins=g.pins+(w.author to PinMark(active,v,actor)))
                event=w.copy(op="pinState",version=v)
                g.members
            }
            "react" -> {
                if(actor !in g.members || w.value !in reactionChoices || g.lines.none { it.id==w.author && !it.system }) return s
                val old=g.reactions[w.author].orEmpty()
                val selection=toggleReaction(old[actor],w.value)
                val result=if(selection.isEmpty()) old-actor else old+(actor to selection)
                next=g.copy(reactions=g.reactions+(w.author to result))
                event=GroupWire("mark",g.id,value=selection.substringAfterLast(' '),members=selection.reactionSet(),author=actor,line=g.lines.first { it.id==w.author },version=v)
                g.members
            }
            "editLine","removeLine" -> {
                val line=g.lines.find { it.id==w.author } ?: return s
                if(actor !in g.members || actor!=line.author) return s
                if(w.op=="editLine" && (line.attachment?.isVideoCircle==true || w.value.length>3000 || (w.value.isBlank() && line.attachment==null))) return s
                next=changeGroupLine(g,line.id,GroupLineChange(v,w.value.takeIf { w.op=="editLine" }))
                g.members
            }
            else -> return s
        }
        val notice=if(w.op in setOf("join","leave","kick")) {
            val person=if(w.op=="kick") w.value else actor
            val name=s.peers.firstOrNull { it.id==person }?.name ?: g.memberNames[person] ?: person.take(8)
            val row=GroupLine(newId(),person,name,"",maxOf(System.currentTimeMillis(),(next.lines.lastOrNull()?.time ?: 0L)+1))
            row.memberEvent(w.op)?.let { next=next.copy(lines=(next.lines+it)) }
            GroupWire("memberEvent",g.id,value=w.op,line=row,version=v)
        } else null
        if(next.members!=g.members) next=next.copy(deliveryRoster=null,
            transportInvitations=(next.scopedInvitationKeys.filterValues { it.version==2 }+next.transportInvitations)
                .filterKeys { it in next.members && it!=identity.id },
            transportRelays=next.transportRelays.filterKeys { it in next.members },transportAdvertisement="",
            sharedFeedPeers=next.sharedFeedPeers.intersect(next.members),
            hybridFeedPeers=next.hybridFeedPeers.intersect(next.members),hybridFeedProbes=next.hybridFeedProbes.intersect(next.members),
            progressivePeers=next.progressivePeers.intersect(next.members),
            progressiveProbes=next.progressivePeers.intersect(next.members))
        fun reachable(ids:Set<String>)=(ids-identity.id).filter { id ->
            s.peers.any { it.id==id } || next.scopedInvitationPeer(identity.id,id)!=null
        }
        val updated=putGroup(discardQueuedGroupContentForRemoved(s,g,next.members),next.copy(version=v))
        var result=broadcastGroupEvent(updated,reachable(recipients),event,
            if(event.op in setOf("line","wallpaper","avatar")) file else null)
        if(notice!=null) result=broadcastGroupEvent(result,reachable(next.members),notice)
        if(next.members!=g.members) {
            val directory=result.groups.first { it.id==g.id }
            result=broadcastGroupEvent(result,reachable(recipients),signGroupMembership(event))
            val joined=directory.members-g.members
            for(recipient in reachable(directory.members)) {
                // New members need the full directory. Existing members already have the retained routes.
                result=shareGroupRoutes(result,directory,recipient,if(recipient in joined) directory.members else joined)
            }
            result=prepareGroupDelivery(result,directory)
        }
        if(w.op!="join") return result
        result=updateSentGroupProposals(result,g.id,actor,GroupProposalStatus.ACCEPTED)
        var joined=if(next.wallpaper!=null) groupSend(result,actor,GroupWire("wallpaper",g.id,version=next.wallpaperVersion),next.wallpaper) else result
        if(next.avatar!=null) joined=groupSend(joined,actor,GroupWire("avatar",g.id,version=next.avatarVersion),next.avatar)
        for(line in next.lines) {
            val pin=next.pins[line.id]?.takeIf { it.active } ?: continue
            val label=if(line.id in next.forwardedLines) "forwarded" else ""
            if(line.id in next.directLines && line.author!=identity.id) line.attachment?.let {
                val local=attachmentVault.readLocal(line.author,it)
                if(local!=null) files.write("file-${identity.id}-${it.id}",local)
                else check(attachmentVault.hasArchived(it)) { "Закреплённое вложение недоступно" }
            }
            joined=groupSend(joined,actor,GroupWire("line",g.id,line=line,version=v,author=label),line.attachment)
            joined=groupSend(joined,actor,GroupWire("pinState",g.id,"true",version=pin.order,author=line.id))
        }
        return joined
    }
    private fun changeGroupLine(g:SubGroup,id:String,change:GroupLineChange):SubGroup {
        if(!validId(id) || change.version <= (g.lineChanges[id]?.version ?: 0L)) return g
        return g.copy(lineChanges=g.lineChanges+(id to change),lines=g.lines.mapNotNull {
            if(it.id!=id) it else change.text?.let { text -> it.copy(text=text) }
        },reactions=if(change.text==null) g.reactions-id else g.reactions)
    }

    private fun applyDirectGroupReaction(s:VaultState,g:SubGroup,peer:String,w:GroupWire):VaultState {
        if(w.author !in g.directLines || w.version !in 1 until Long.MAX_VALUE-1 ||
            w.value.length>512 || w.value.reactionSet().joinToString(" ")!=w.value) return s
        val key="${w.author}/$peer"
        if(w.version<=(g.directReactionVersions[key] ?: 0L)) return s
        val reactions=g.reactions[w.author].orEmpty()
        return putGroup(s,g.copy(directReactionVersions=g.directReactionVersions+(key to w.version),
            reactions=g.reactions+(w.author to if(w.value.isEmpty()) reactions-peer else reactions+(peer to w.value))))
    }
    private fun receiveGroup(s:VaultState,peer:String,e:Event,historyTime:Long?=null,repair:Boolean=false):VaultState {
        val w=codec.decodeFromString(GroupWire.serializer(),e.text); require(validId(w.group))
        if(w.op=="directPin") {
            val active=w.value.toBooleanStrictOrNull() ?: return s
            if(w.version !in 1 until Long.MAX_VALUE-1) return s
            return directPin(s,peer,w.group,PinMark(active,w.version,peer))
        }
        val g=s.groups.firstOrNull { it.id==w.group }
        if(w.op=="revokeInvite") {
            if(g==null || historyTime!=null || w.version !in 1 until Long.MAX_VALUE-1 ||
                e.attachment!=null || g.admin!=peer || !g.invited || w.version<=g.invitationVersion) return s
            return putGroup(s,g.copy(closed=true,version=maxOf(g.version,w.version)))
        }
        if(g?.closed==true && peer==g.admin && w.op=="invite" && historyTime==null &&
            w.value.length in 1..64 && w.version in 0 until Long.MAX_VALUE-1 &&
            (if(g.invited) w.version>=g.version else w.version>g.version)) {
            return putGroup(s,g.copy(closed=false,invited=true,title=w.value,members=setOf(peer),
                version=maxOf(g.version,w.version),invitationEventId=e.id,invitationVersion=w.version))
        }
        if(g==null) {
            if(w.op!="invite" || w.value.length !in 1..64) return s
            if(w.version !in 0 until Long.MAX_VALUE-1) return s
            if(s.events.any { previous -> previous.origin==peer && previous.isGroupWire("revokeInvite") &&
                    codec.decodeFromString<GroupWire>(previous.text).let {
                        it.group==w.group && it.version>w.version && it.version<Long.MAX_VALUE-1
                    } }) return s
            val invited=putGroup(s,SubGroup(w.group,peer,w.value,setOf(peer),invited=true,invitationEventId=e.id,invitationVersion=w.version))
            return s.events.asSequence().filter { it.kind==Kind.GROUP && it.origin==peer && it.id!=e.id }
                .filter { val pending=codec.decodeFromString<GroupWire>(it.text); pending.group==w.group && pending.op!="invite" }
                .fold(invited) { acc,event -> receiveGroup(acc,peer,event,historyTime) }
        }
        if(g.closed) return s
        if(w.op=="meshAlbumCancel") {
            if(e.attachment!=null || g.invited || identity.id !in g.members || peer !in g.members ||
                !hasGroupLink(s,g,peer) || w.author!=peer) return s
            val cancellation=AlbumCancellation.parse(w.value) ?: return s
            return putGroup(s,g.cancelPhoto(peer,cancellation))
        }
        if(w.op=="meshRouteAck") {
            if(historyTime!=null || e.attachment!=null || g.invited || identity.id !in g.members || peer !in g.members ||
                !hasGroupLink(s,g,peer) || w.author !in setOf("","confirmed")) return s
            if(w.members!=g.members) {
                if(w.members.any { it !in g.members } && System.currentTimeMillis()-e.timestamp in 0..300_000L)
                    error("Ожидаем список участников группы")
                return s
            }
            val shared=if(w.value==app.submarine.net.SHARED_GROUP_FEED) g.sharedFeedPeers+peer else g.sharedFeedPeers-peer
            val hybrid=if(w.version>=app.submarine.net.HYBRID_GROUP_FEED_VERSION && peer in shared)
                g.hybridFeedPeers+peer else g.hybridFeedPeers-peer
            val updated=g.copy(progressivePeers=g.progressivePeers+peer,sharedFeedPeers=shared,hybridFeedPeers=hybrid)
            val saved=rerouteGroupContactRequests(putGroup(s,updated),updated)
            return if(w.author=="confirmed") saved else groupSend(saved,peer,
                GroupWire("meshRouteAck",g.id,value=app.submarine.net.SHARED_GROUP_FEED,members=g.members,
                    version=app.submarine.net.HYBRID_GROUP_FEED_VERSION,author="confirmed"))
        }
        if(w.op=="meshMembership") {
            if(historyTime!=null || e.attachment!=null) return s
            return receiveGroupMembership(s,g,peer,w)
        }
        if(w.op in setOf("inviteSuggest","inviteWithdraw","inviteDecision")) {
            if(historyTime!=null || e.attachment!=null) return s
            return receiveGroupProposal(s,g,peer,w)
        }
        if(w.op=="meshRouteRepair") {
            if(historyTime!=null || e.attachment!=null || peer!=g.admin || g.admin==identity.id ||
                g.invited || identity.id !in g.members || w.members!=g.members) return s
            val updated=g.copy(progressiveProbes=g.progressiveProbes.intersect(g.progressivePeers),
                hybridFeedProbes=g.hybridFeedProbes.intersect(g.hybridFeedPeers))
            val advertised=advertiseGroupRoute(putGroup(s,updated),updated,requestRoutes=true)
            return prepareGroupDelivery(advertised,advertised.groups.first { it.id==g.id })
        }
        if(w.op=="meshRoute" || w.op=="meshRouteRelay") {
            if(historyTime!=null || e.attachment!=null) return s
            if(w.op=="meshRouteRelay" && peer==g.admin && (g.invited || w.members.any { it !in g.members })) {
                // The administrator's membership event may be delivered after this route.
                if(System.currentTimeMillis()-e.timestamp in 0..300_000L) error("Ожидаем список участников группы")
            }
            return receiveGroupRoute(s,g,peer,w)
        }
        if(w.op=="meshRoster" || w.op=="meshReady" || w.op=="meshActive") {
            if(historyTime!=null) return s
            return receiveGroupDelivery(s,g,peer,w)
        }
        if(w.op=="meshLine" || w.op=="meshReaction") {
            if(g.invited || identity.id !in g.members || peer !in g.members || !hasGroupLink(s,g,peer)) return s
            val epoch=if(w.op=="meshLine") w.version else w.members.singleOrNull()?.toLongOrNull() ?: return s
            if(epoch !in 1 until Long.MAX_VALUE-1) return s
            if(historyTime==null && epoch>(g.deliveryRoster?.version ?: g.version)) error("Ожидаем список участников группы")
            if(w.op=="meshReaction") {
                if(e.attachment!=null) return s
                if(w.author !in g.directLines && validId(w.author) && w.author !in g.lineChanges)
                    error("Ожидаем сообщение для реакции")
                return applyDirectGroupReaction(s,g,peer,w)
            }
            val row=w.line?.takeIf { validId(it.id) && it.author==peer && it.name.length in 1..32 &&
                it.attachment==e.attachment && it.text.length<=3000 && (it.text.isNotBlank() || e.attachment!=null) &&
                it.time>0L && !it.system } ?: return s
            val ref=if(validId(w.author)) runCatching { codec.decodeFromString<ReplyReference>(w.value) }.getOrNull()
                ?.takeIf { it.messageId==w.author && it.excerpt.length<=500 && it.attachmentName.length<=180 } else null
            val change=g.lineChanges[row.id]
            if(change!=null && change.text==null) return s
            val local=row.copy(text=change?.text ?: row.text,
                time=minOf(row.time,historyTime ?: (System.currentTimeMillis()+60_000L)),album=w.albumPart(row.attachment))
            return addDirectGroupLine(s,g,local,ref,w.author=="forwarded")
        }
        if(w.op in groupContactOps && g.admin!=identity.id && peer!=g.admin) {
            if(historyTime!=null || e.attachment!=null || w.author!=peer || !hasGroupLink(s,g,peer)) return s
            return receiveGroupContactForSelf(s,g,peer,w)
        }
        if(g.admin==identity.id) {
            if(historyTime==null) return adminAction(s,g,peer,w,if(w.op=="say") e.attachment else null,groupLineId(e),e.timestamp)
            return restoreGroupRequest(s,g,peer,e,w,historyTime)
        }
        if(peer!=g.admin) return s
        if(w.op in groupContactOps) {
            if(historyTime!=null || e.attachment!=null) return s
            return receiveGroupContactForSelf(s,g,w.author,w)
        }
        return when(w.op) {
            "memberEvent" -> {
                val line=w.line?.memberEvent(w.value)
                if(line==null || e.attachment!=null || g.lines.any { it.id==line.id }) s
                else putGroup(s,g.copy(lines=(g.lines+line).sortedWith(groupLineOrder)))
            }
            "avatar" -> if(w.version>g.avatarVersion && (e.attachment==null || e.attachment.mime=="image/jpeg"))
                putGroup(s,g.copy(avatar=e.attachment,avatarVersion=w.version)) else s
            "wallpaper" -> if(w.version>g.wallpaperVersion && (e.attachment==null || e.attachment.mime=="image/jpeg")) putGroup(s,g.copy(wallpaper=e.attachment,wallpaperVersion=w.version)) else s
            "status" -> if(w.version>g.statusVersion && w.value.length<=80) putGroup(s,g.copy(status=w.value,statusVersion=w.version)) else s
            "roster" -> if(w.version<=g.version || !validGroupMembership(g,w)) s else applyGroupMembership(s,g,w)
            "delete" -> putGroup(s,g.copy(closed=true,lines=emptyList(),reactions=emptyMap()))
            "albumCancel" -> {
                val cancellation=AlbumCancellation.parse(w.value) ?: return s
                if(e.attachment!=null || w.author !in g.members) return s
                putGroup(s,g.cancelPhoto(w.author,cancellation))
            }
            "editLine","removeLine" -> putGroup(s,changeGroupLine(g,w.author,GroupLineChange(w.version,w.value.takeIf { w.op=="editLine" })))
            "line" -> w.line?.takeIf { validId(it.id) && it.attachment==e.attachment && it.text.length<=3000 && (it.id in g.pendingLineIds || g.lines.none { l->l.id==it.id }) }?.let {
                val reference=if(validId(w.author) && w.value.isNotEmpty()) runCatching {codec.decodeFromString<ReplyReference>(w.value)}.getOrNull() else null
                val pending=if(repair || it.author!=identity.id) null else g.lines.firstOrNull { line -> line.id==it.id && line.id in g.pendingLineIds }
                    ?: g.lines.firstOrNull { line -> line.id in g.pendingLineIds && line.text==it.text && line.attachment==it.attachment &&
                        (line.id in g.forwardedLines)==(w.author=="forwarded") && g.replies[line.id]?.messageId==reference?.messageId }
                val oldId=pending?.id ?: it.id
                val change=g.lineChanges[it.id]
                val lines=g.lines.filterNot { line -> line.id==oldId } + if(change!=null && change.text==null) emptyList() else
                    listOf(it.copy(time=pending?.time ?: it.time,text=change?.text ?: it.text,album=w.albumPart(it.attachment) ?: pending?.album))
                putGroup(s,g.copy(pendingLineIds=g.pendingLineIds-oldId,replies=(g.replies-oldId)+(reference?.let { ref -> mapOf(it.id to ref) } ?: emptyMap()),
                    forwardedLines=(g.forwardedLines-oldId)+if(w.author=="forwarded") setOf(it.id) else emptySet(),
                    hiddenLines=if(oldId in g.hiddenLines) g.hiddenLines-oldId+it.id else g.hiddenLines,
                    pendingRemovals=if(oldId in g.pendingRemovals) g.pendingRemovals-oldId+it.id else g.pendingRemovals,lines=lines.sortedBy { l->l.time }))
            }?:s
            "pinState" -> {
                val active=w.value.toBooleanStrictOrNull() ?: return s
                if(!validId(w.author) || w.version <= (g.pins[w.author]?.order ?: 0)) s
                else putGroup(s,g.copy(pins=g.pins+(w.author to PinMark(active,w.version,peer))))
            }
            "mark" -> { val id=w.line?.id?:return s; val key=id+"/"+w.author; if(w.version <= (g.reactionVersions[key]?:0L)) return s; val selection=if(w.members.isEmpty()) w.value else w.members.filter { it in reactionChoices }.joinToString(" "); val old=g.reactions[id].orEmpty()
                val queue=if(w.author==identity.id) g.pendingReactions[id].orEmpty() else emptyList()
                val match=queue.indexOfFirst { it.reactionSet()==selection.reactionSet() }
                val remaining=if(match<0) emptyList() else queue.drop(match+1)
                val displayed=remaining.lastOrNull() ?: selection
                val pending=if(w.author!=identity.id) g.pendingReactions else
                    if(remaining.isEmpty()) g.pendingReactions-id else g.pendingReactions+(id to remaining)
                putGroup(s,g.copy(pendingReactions=pending,reactionVersions=g.reactionVersions+(key to w.version),
                    reactions=g.reactions+(id to if(displayed.isEmpty()) old-w.author else old+(w.author to displayed)))) }
            else -> s
        }
    }

    internal suspend fun recoverTrimmedGroupHistory() = withContext(Dispatchers.IO) {
        val marker="group-history-repair-v2-${identity.id}"
        if(files.exists(marker)) return@withContext
        var missingFile=false
        change { original ->
            val candidates=original.groups.filter { !it.closed && !it.invited && identity.id in it.members && it.lines.size>=2000 }
                .associateBy { it.id }
            if(candidates.isEmpty()) return@change original
            val ids=candidates.mapValues { (_,group) -> group.lines.mapTo(hashSetOf()) { it.id } }
            var restored=original
            for(event in original.events) {
                if(event.kind!=Kind.GROUP || event.origin==identity.id || event.origin!=event.chatId) continue
                val wire=try { codec.decodeFromString<GroupWire>(event.text) }
                    catch(_:kotlinx.serialization.SerializationException) { continue }
                if(wire.op!="line" && wire.op!="meshLine") continue
                val initial=candidates[wire.group] ?: continue
                val row=wire.line ?: continue
                val seen=ids.getValue(initial.id)
                if(!validId(row.id) || row.system || row.time<=0L || row.id in seen || row.id in initial.hiddenLines ||
                    initial.lineChanges[row.id]?.let { it.text==null }==true) continue
                if(row.attachment!=event.attachment || row.id in initial.pendingLineIds) continue
                if(wire.op=="line" && (event.origin!=initial.admin || row.author !in initial.members)) continue
                if(wire.op=="meshLine" && (wire.version!=(initial.deliveryRoster?.version ?: initial.version) ||
                    event.origin !in initial.members || !hasGroupLink(original,initial,event.origin))) continue
                if(row.attachment?.let { !files.exists("file-${event.origin}-${it.id}") && !attachmentVault.hasArchived(it) }==true) {
                    missingFile=true
                    continue
                }
                val next=receiveGroup(restored,event.origin,event,System.currentTimeMillis(),repair=true)
                if(next!==restored && next.groups.any { group -> group.id==initial.id && group.lines.any { it.id==row.id } }) {
                    seen.add(row.id)
                    restored=next
                }
            }
            restored
        }
        if(!missingFile) files.write(marker,byteArrayOf(1))
    }

    private fun restoreGroupRequest(s:VaultState,group:SubGroup,peer:String,event:Event,wire:GroupWire,time:Long):VaultState {
        if(peer !in group.members) return s
        if(wire.op=="say") {
            val id=groupLineId(event)
            if(group.lines.any { it.id==id } || group.lineChanges[id]?.let { it.text==null }==true ||
                wire.value.length>3000 || (wire.value.isBlank() && event.attachment==null)) return s
            val name=group.memberNames[peer] ?: s.peers.firstOrNull { it.id==peer }?.displayName ?: peer.take(8)
            val line=GroupLine(id,peer,name,group.lineChanges[id]?.text ?: wire.value,minOf(event.timestamp,time),
                event.attachment,album=wire.albumPart(event.attachment))
            val lines=(group.lines+line).sortedBy { it.time }
            val reply=group.lines.firstOrNull { it.id==wire.author && !it.system }?.let {
                ReplyReference(it.id,it.author,radiogramPreview(it.text).take(500),it.attachment?.name.orEmpty())
            }
            return putGroup(s,group.copy(lines=lines,
                replies=if(reply==null) group.replies else group.replies+(id to reply),
                forwardedLines=if(wire.author=="forwarded") group.forwardedLines+id else group.forwardedLines))
        }
        if(wire.op!="editLine" && wire.op!="removeLine") return s
        val line=group.lines.firstOrNull { it.id==wire.author && it.author==peer } ?: return s
        if(wire.op=="editLine" && (wire.value.length>3000 || (wire.value.isBlank() && line.attachment==null))) return s
        if(line.time>time) return s
        // Historical requests have no authoritative group revision. Never promote one above a live change.
        if((group.lineChanges[line.id]?.version ?: 0L)>0L) return s
        val text=wire.value.takeIf { wire.op=="editLine" }
        val lines=group.lines.mapNotNull { if(it.id!=line.id) it else text?.let { value -> it.copy(text=value) } }
        return putGroup(s,group.copy(lines=lines,lineChanges=group.lineChanges+(line.id to GroupLineChange(0L,text)),
            reactions=if(text==null) group.reactions-line.id else group.reactions))
    }
    suspend fun profile(name: String, status: String, avatar:String?=null) {
        require(name.trim().length in 1..32 && status.length <= 80)
        change { state ->
            val now=System.currentTimeMillis()
            val dynamic=state.macroProfileRevision>0 || status.macroNames().isNotEmpty() || state.status.macroNames().isNotEmpty()
            val changed=status!=state.status
            state.copy(name=name.trim(),status=status,avatar=avatar ?: state.avatar,
                statusActivity=if(changed && !dynamic) state.statusActivity+(identity.id to now) else state.statusActivity,
                macroProfileRevision=if(changed && dynamic) maxOf(now,state.macroProfileRevision+1) else state.macroProfileRevision)
        }
    }
    internal suspend fun avatarImage(uri:Uri?):String = if(uri == null) "" else withContext(Dispatchers.IO) {
            val bitmap = if(android.os.Build.VERSION.SDK_INT < 28) app.submarine.data.legacyBitmap(context.contentResolver,uri, 512) else android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(context.contentResolver,uri)) { decoder,info,_ ->
                val ratio = minOf(1f,512f/maxOf(info.size.width,info.size.height))
                decoder.setTargetSize(maxOf(1,(info.size.width*ratio).toInt()),maxOf(1,(info.size.height*ratio).toInt()))
                decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
            }
            try {
                val output = java.io.ByteArrayOutputStream()
                var quality = 90
                do { output.reset(); bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG,quality,output); quality -= 15 } while(output.size() > 48_000 && quality >= 15)
                val encoded = Base64.encodeToString(output.toByteArray(),Base64.NO_WRAP)
                require(encoded.length <= 65_536) { "Фото слишком сложное. Выберите другое изображение." }
                encoded
            } finally { bitmap.recycle() }
        }
    suspend fun setAvatar(uri:Uri?) {
        val avatar=avatarImage(uri)
        change { it.copy(avatar = avatar) }
    }
    suspend fun finishProfile(name:String,status:String,photo:Uri?) {
        finishProfileWithAvatar(name,status,avatarImage(photo))
    }

    internal suspend fun finishProfileWithAvatar(name:String,status:String,avatar:String) {
        require(name.trim().length in 1..32 && status.length<=80)
        change { check(!it.profileComplete);it.copy(name=name.trim(),status=status.trim(),avatar=avatar,profileComplete=true) }
    }
    internal suspend fun exportRouterBot(uri:Uri,groupId:String,password:CharArray)=withContext(Dispatchers.IO) {
        try {
            check(BuildConfig.GROUP_BOT)
            val token=app.submarine.net.YandexAccount(context).accessToken()
            val profile=mutex.withLock {
                val s=mutable.value
                val group=s.groups.firstOrNull {
                    it.id==groupId && !it.invited && !it.closed && identity.id in it.members && identity.id!=it.admin
                } ?: error("Дождитесь подтверждения вступления в группу")
                require(!group.noAdminRelay) { context.getString(app.submarine.R.string.group_no_admin_relay_router) }
                val admin=s.peers.firstOrNull { it.id==group.admin && it.diskUrl.isNotBlank() && it.encryptionKey.isNotBlank() }
                    ?: error("Сначала обменяйтесь приглашениями с администратором")
                require(app.submarine.net.PostQuantumCloud.importPublic(Base64.decode(admin.encryptionKey,Base64.NO_WRAP))==null) {
                    "Для бота нужен обычный QR администратора"
                }
                check(s.profileComplete && s.diskUrl.isNotBlank() && s.diskPath.isNotBlank())
                cloudCrypto.publicKey()
                val bitmap=Bitmap.createBitmap(128,128,Bitmap.Config.ARGB_8888)
                val icon=try {
                    val drawable=checkNotNull(context.getDrawable(app.submarine.R.mipmap.ic_launcher_bot))
                    drawable.setBounds(0,0,bitmap.width,bitmap.height)
                    drawable.draw(android.graphics.Canvas(bitmap))
                    val encoded=java.io.ByteArrayOutputStream()
                    check(bitmap.compress(Bitmap.CompressFormat.PNG,100,encoded))
                    Base64.encodeToString(encoded.toByteArray(),Base64.NO_WRAP)
                } finally { bitmap.recycle() }
                RouterBotProfile(identity.id,identity.transferable(),files.read("cloud-key-v1"),
                    s.name,s.status,icon,admin.copy(avatar=""),ProfileGroup(group),s.diskPath,token,System.currentTimeMillis(),s.avatar,s.diskUrl,
                    directInvitation=encodeInvitationLink(cloudCrypto.invitation(s.name,s.diskUrl)))
            }
            try {
                checkNotNull(context.contentResolver.openOutputStream(uri,"wt")).use { ProfileArchive.writeBot(profile,password,it) }
            } finally { profile.cloud.fill(0); profile.signer.secret.fill(0) }
        } finally { password.fill('0') }
    }

    internal suspend fun importRouterBot(uri:Uri,password:CharArray)=withContext(Dispatchers.IO) {
        try {
            check(BuildConfig.GROUP_BOT)
            val saved=checkNotNull(context.contentResolver.openInputStream(uri)) { "Файл недоступен" }.use {
                ProfileArchive.readBot(password,it)
            }
            try {
                require(!saved.group.invited && saved.group.admin==saved.admin.id && saved.identity!=saved.admin.id &&
                    saved.identity in saved.group.members && saved.identity==Identity(restored=app.submarine.net.TransferSigner(saved.signer)).id)
                require(saved.diskPath.startsWith("app:/submarine-") && validId(saved.diskPath.removePrefix("app:/submarine-")))
                val url=saved.diskUrl.ifBlank {
                    try { app.submarine.net.YandexAccount(context).botDiskUrl(saved.diskPath,saved.token) }
                    catch(e:Exception) {
                        throw IllegalStateException("Старый файл не содержит адрес папки. Нужен свежий экспорт из прежней сборки с действующим входом.",e)
                    }
                }
                val profile=TransferProfile(saved.signer,saved.cloud,saved.name,saved.status,saved.avatar,
                    listOf(saved.admin),saved.diskPath,url,exportedAt=saved.exportedAt,groups=listOf(saved.group))
                mutex.withLock {
                    check(ready.value && !mutable.value.profileComplete && mutable.value.peers.isEmpty())
                    validateProfile(profile)
                    files.write("profile-install",codec.encodeToString(profile).toByteArray())
                    installProfile(profile)
                }
            } finally { saved.cloud.fill(0); saved.signer.secret.fill(0) }
        } finally { password.fill('0') }
    }

    suspend fun exportProfile(uri:Uri,password:CharArray)=withContext(Dispatchers.IO) {
        try {
            val profile=mutex.withLock {
                val s=mutable.value
                check(ready.value && s.profileComplete)
                cloudCrypto.publicKey()
                val pqFile=app.submarine.net.PostQuantumCloud.PRIVATE_KEY_FILE
                TransferProfile(identity.transferable(),files.read("cloud-key-v1"),s.name,s.status,s.avatar,s.peers.map {it.copy(avatar="")},s.diskPath,s.diskUrl,
                    if(files.exists(pqFile)) files.read(pqFile) else null,System.currentTimeMillis(),
                    s.groups.filter { !it.closed && (it.invited || identity.id in it.members) }.map(::ProfileGroup))
            }
            checkNotNull(context.contentResolver.openOutputStream(uri,"wt")) {"Не удалось открыть файл для записи"}.use { ProfileArchive.write(profile,password,it) }
            profile.groups.size
        } finally {password.fill('0')}
    }
    suspend fun importProfile(uri:Uri,password:CharArray)=withContext(Dispatchers.IO) {
        try {
            val archive=checkNotNull(context.contentResolver.openInputStream(uri)) {"Файл недоступен"}.use {ProfileArchive.read(password,it)}
            mutex.withLock {
                check(ready.value && !mutable.value.profileComplete && mutable.value.peers.isEmpty()) {"Импорт доступен при создании профиля на новом устройстве"}
                validateProfile(archive)
                files.write("profile-install",codec.encodeToString(archive).toByteArray())
                installProfile(archive)
            }
        } finally {password.fill('0')}
    }
    private fun validateProfile(p:TransferProfile) {
        require(p.name.trim().length in 1..32 && p.status.length<=80 && p.avatar.length<=65_536 && p.contacts.size<=CONTACT_LIMIT)
        val restored=Identity(restored=app.submarine.net.TransferSigner(p.signer))
        require(p.contacts.all { it.id.matches(Regex("[a-f0-9]{64}")) && it.id!=restored.id && it.port in 1..65535 && (it.diskUrl.isEmpty() || app.submarine.net.validPublicDiskUrl(it.diskUrl)) })
        require(p.contacts.distinctBy {it.id}.size==p.contacts.size)
        val identityPattern=Regex("[a-f0-9]{64}")
        require(p.groups.distinctBy { it.id }.size==p.groups.size && p.groups.all { group ->
            validId(group.id) && group.title.length in 1..64 && group.status.length<=80 &&
                group.version>=0 && group.statusVersion>=0 && group.admin in group.members &&
                (group.invited || restored.id in group.members) && group.members.size+group.pending.size<=GROUP_SIZE_LIMIT &&
                group.pending.none { it in group.members } &&
                (group.members+group.pending).all(identityPattern::matches) &&
                group.memberNames.all { (id,name) -> id in group.members && name.length in 1..32 } &&
                group.invitationVersion in 0..group.version &&
                group.scopedInvitationKeys.all { (id,key) -> id!=restored.id && id in group.members &&
                    (restored.id==group.admin || id==group.admin) && key.fingerprint==id && key.version==2 &&
                    key.name.length in 1..32 && app.submarine.net.verifyCloudInvitation(key) } &&
                (group.relay?.let { group.invited && it.broker.isAccountFingerprint() && validId(it.request) &&
                    it.expiresAt>0 && group.admin in group.scopedInvitationKeys } ?: true) &&
                group.openRelayRequests.size<=group.pending.size &&
                group.openRelayRequests.all { restored.id==group.admin && it.target in group.pending &&
                    it.proposer in group.members && validId(it.id) && it.status==GroupProposalStatus.SENT &&
                    it.relayVersion in 1..group.version }
        }) { "Некорректный список групп в файле профиля" }
        require(p.diskPath.isEmpty() || validId(p.diskPath.removePrefix("app:/submarine-")) && p.diskPath.startsWith("app:/submarine-"))
        require(p.diskUrl.isEmpty() || p.diskPath.isNotEmpty() && app.submarine.net.validPublicDiskUrl(p.diskUrl))
        require(p.cloud.size in 1..8192)
        p.xWing?.let { require(it.size in 1..8192); app.submarine.net.PostQuantumCloud.importPrivate(it) }
        com.google.crypto.tink.hybrid.HybridConfig.register()
        val handle=com.google.crypto.tink.CleartextKeysetHandle.read(com.google.crypto.tink.BinaryKeysetReader.withBytes(p.cloud))
        val probe="Submarine".toByteArray()
        val ciphertext=handle.publicKeysetHandle.getPrimitive(com.google.crypto.tink.HybridEncrypt::class.java).encrypt(probe,probe)
        require(handle.getPrimitive(com.google.crypto.tink.HybridDecrypt::class.java).decrypt(ciphertext,probe).contentEquals(probe))
    }
    @Synchronized private fun installProfile(p:TransferProfile) {
        val restored=Identity(restored=app.submarine.net.TransferSigner(p.signer))
        val now=System.currentTimeMillis()
        val cutoff=if(p.diskPath.isEmpty()) 0L else p.exportedAt.takeIf { it in 1..now } ?: now
        val next=VaultState(name=p.name,status=p.status,avatar=p.avatar,peers=p.contacts,groups=p.groups.map(ProfileGroup::restore),
            diskPath=p.diskPath,diskUrl=p.diskUrl,diskHistoryCutoff=cutoff)
        files.write("profile-signer",codec.encodeToString(p.signer).toByteArray())
        files.write("cloud-key-v1",p.cloud)
        p.xWing?.let { files.write(app.submarine.net.PostQuantumCloud.PRIVATE_KEY_FILE,it) }
        history.save(next)
        files.delete("profile-install")
        identity=restored
        crypto=null
        publishState(next)
    }
    suspend fun typography(scale: Float,style: String,bold: Boolean) {
        require(scale.isFinite() && scale in 1f..1.6f)
        change {
            require(style in setOf("system","sans","serif","mono") ||
                (style == it.customFontStyle && customFontFile(context, style)?.isFile == true))
            it.copy(fontScale = scale,fontStyle = style,boldText = bold)
        }
    }
    suspend fun importFont(uri: Uri) = withContext(Dispatchers.IO) {
        val style = "custom:" + newId()
        val file = requireNotNull(customFontFile(context, style))
        file.parentFile?.mkdirs()
        val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }?.trim()?.take(100).orEmpty().ifBlank { "Свой шрифт" }
        var oldStyle = ""
        try {
            val input = context.contentResolver.openInputStream(uri) ?: error("Не удалось открыть файл шрифта")
            input.use { source -> file.outputStream().use { output ->
                val buffer = ByteArray(16384)
                var total = 0L
                while (true) {
                    val n = source.read(buffer)
                    if (n < 0) break
                    total += n
                    require(total <= 64L * 1024 * 1024) { "Размер шрифта превышает 64 МБ" }
                    output.write(buffer, 0, n)
                }
            } }
            val valid = runCatching {
                val signature = file.inputStream().use { java.io.DataInputStream(it).readInt() }
                require(signature == 0x00010000 || signature == 0x4F54544F || signature == 0x74727565)
                if(android.os.Build.VERSION.SDK_INT>=29) android.graphics.fonts.Font.Builder(file).build()
                android.graphics.Typeface.createFromFile(file)
            }.isSuccess
            require(valid) { "Не удалось прочитать шрифт. Выберите файл TTF или OTF." }
            change {
                oldStyle = it.customFontStyle
                it.copy(fontStyle = style, customFontStyle = style, customFontName = name)
            }
        } finally {
            if (state.value.customFontStyle != style) file.delete()
        }
        customFontFile(context, oldStyle)?.delete()
        Unit
    }
    suspend fun themeMode(mode: String) { require(mode in setOf("system","light","dark")); change { it.copy(themeMode = mode) } }
    suspend fun roundedSubmarine(enabled:Boolean) = change { it.copy(roundedSubmarine=enabled) }
    suspend fun animateCompactSubmarine(enabled:Boolean)=change { it.copy(animateCompactSubmarine=enabled) }
    suspend fun contactSubmarineRim(enabled:Boolean)=change {
        it.copy(contactSubmarineRim=enabled,contactSubmarineTimer=!enabled && it.contactSubmarineTimer)
    }
    suspend fun contactSubmarineTimer(enabled:Boolean)=change {
        it.copy(contactSubmarineTimer=enabled,contactSubmarineRim=!enabled && it.contactSubmarineRim)
    }
    suspend fun connectionBezelRange(range:ConnectionBezelRange)=change { it.copy(connectionBezelRange=range) }
    suspend fun contactSubmarinePorthole(enabled:Boolean)=change { it.copy(contactSubmarinePorthole=enabled) }
    suspend fun contactSubmarineShine(enabled:Boolean)=change { it.copy(contactSubmarineShine=enabled) }
    suspend fun contactSubmarineRelief(enabled:Boolean)=change { it.copy(contactSubmarineRelief=enabled) }
    suspend fun conversationWallpaperAccent(enabled:Boolean)=change { it.copy(conversationWallpaperAccent=enabled) }
    suspend fun scrollMediaMode(mode:ScrollMediaMode) = change { it.copy(scrollMediaMode=mode) }
    suspend fun setReadReceipts(enabled: Boolean) = change { it.copy(sendReadReceipts = enabled) }
    suspend fun removePeer(id: String, history: Boolean) = change { s ->
        val ids = s.events.filter { it.chatId == id }.map { it.id }.toSet()
        val cancelledRequests=s.events.asSequence().filter { it.id in s.outbox && it.isGroupWire("contactAsk") }
            .filter { event -> s.groups.any { event.isGroupContactAskFor(it,id) } }.map { it.id }.toSet()
        val groups=s.groups.map { group ->
            if(id in group.requestedContacts || id in group.contactRequests)
                group.copy(requestedContacts=group.requestedContacts-id,contactRequests=group.contactRequests-id)
            else group
        }
        s.copy(chatFavorites=if(history) s.chatFavorites-id else s.chatFavorites,chatPins=if(history) s.chatPins-id else s.chatPins,peers = s.peers.filterNot { it.id == id },contactVkInvites=s.contactVkInvites-id,nickTints=s.nickTints-id,statusActivity=s.statusActivity-id,contactPresence=s.contactPresence-id,
            groups=groups,outbox=s.outbox.filterNot { it in ids || it in cancelledRequests },
            diskHistoryContacts=s.diskHistoryContacts-id,diskHistoryPending=s.diskHistoryPending-id,
            unreadReactions=if(history) s.unreadReactions-id else s.unreadReactions,
            events = if(history) s.events.filterNot { it.chatId == id } else s.events,
            localTimelineTimes = if(history) s.localTimelineTimes - s.events.filter { it.chatId == id }.map { it.id }.toSet() else s.localTimelineTimes,
            delivered = if(history) s.delivered-ids else s.delivered,
            seen = if(history) s.seen-ids else s.seen,
            hiddenMessages = if(history) s.hiddenMessages-ids else s.hiddenMessages,
            callHistory = if(history) s.callHistory.filterNot { it.peer == id } else s.callHistory)
    }
    suspend fun palette(value: String) { require(value in setOf("ocean","blue","violet","amber","rose","graphite")); change { it.copy(themePalette = value) } }
    suspend fun visualEffect(value: String) { require(value in setOf("off","blur","glass")); change { it.copy(visualEffect = value) } }
    private suspend fun encodeWallpaper(uri:Uri):ByteArray = withContext(Dispatchers.IO) {
            val bitmap = if(android.os.Build.VERSION.SDK_INT < 28) legacyBitmap(context.contentResolver,uri,1280) else android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(context.contentResolver,uri)) { decoder,info,_ ->
                val scale = minOf(1f,1280f/maxOf(info.size.width,info.size.height))
                decoder.setTargetSize(maxOf(1,(info.size.width*scale).toInt()),maxOf(1,(info.size.height*scale).toInt()))
                decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
            }
            try { val out = java.io.ByteArrayOutputStream(); bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG,82,out)
                out.toByteArray()
            } finally { bitmap.recycle() }
    }
    suspend fun groupAvatar(id:String,uri:Uri?) {
        val file=uri?.let {
            val bytes=Base64.decode(avatarImage(it),Base64.NO_WRAP)
            val item=Attachment(newId(),"group-avatar.jpg","image/jpeg",bytes.size,digest(bytes))
            withContext(Dispatchers.IO) { files.write("file-${identity.id}-${item.id}",bytes) }
            item
        }
        change { state ->
            val group=state.groups.first { it.id==id }
            require(!group.closed && group.admin==identity.id)
            adminAction(state,group,identity.id,GroupWire("avatar",id),file)
        }
    }
    suspend fun groupWallpaper(id:String,uri:Uri?) {
        val file=uri?.let {
            val bytes=encodeWallpaper(it)
            val item=Attachment(newId(),"group-wallpaper.jpg","image/jpeg",bytes.size,digest(bytes))
            withContext(Dispatchers.IO) { files.write("file-${identity.id}-${item.id}",bytes) }
            item
        }
        change { state ->
            val group=state.groups.first { it.id==id }
            require(!group.closed && group.admin==identity.id)
            adminAction(state,group,identity.id,GroupWire("wallpaper",id),file)
        }
    }
    suspend fun wallpaper(list: Boolean, uri: Uri?) {
        val key = if(uri==null) "" else withContext(Dispatchers.IO) {
            val name="wallpaper-${newId()}"; files.write(name,encodeWallpaper(uri)); name
        }
        var old=""
        change {
            old=if(list) it.listWallpaper else it.chatWallpaper
            if(list) it.copy(listWallpaper=key) else it.copy(chatWallpaper=key)
        }
        if(old.isNotEmpty() && old!=state.value.listWallpaper && old!=state.value.chatWallpaper) {
            withContext(Dispatchers.IO) { files.delete(old) }
        }
    }
    suspend fun wallpaperBytes(key: String): ByteArray = withContext(Dispatchers.IO) { require(key.startsWith("wallpaper-")); files.read(key) }
    fun addresses(): List<String> = runCatching { NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }.flatMap { it.inetAddresses.toList() }.filter { !it.isLoopbackAddress && !it.isLinkLocalAddress && it.hostAddress?.contains(':') == false }.mapNotNull { it.hostAddress }.distinct() }.getOrDefault(emptyList())
    internal fun supportsPostQuantumInvitation(): Boolean = app.submarine.net.PostQuantumCloud.supportsInvitation(files)

    fun invitation(postQuantum: Boolean = false, direct: Boolean = false): String {
        require(!postQuantum || (!direct && state.value.diskUrl.isNotEmpty())) { "Для постквантового приглашения подключите Яндекс Диск" }
        val value = if(!direct && state.value.diskUrl.isNotEmpty()) cloudCrypto.invitation(state.value.name,state.value.diskUrl,postQuantum)
            else {
                val ygg=yggdrasilInvitationHost.value.takeIf { state.value.yggdrasilEnabled }
                val hosts=addresses().take(if(ygg==null) 16 else 15)+listOfNotNull(ygg)
                app.submarine.net.signedDirectInvitation(identity,state.value.name,hosts,
                    encryptionKey=if(ygg==null) "" else cloudCrypto.publicKey())
            }
        return encodeInvitationLink(value)
    }
    fun parseInvitation(input: String, requireSupportedTransport: Boolean = false): Invitation {
        val value=decodeInvitationLink(input)
        require(value.version in 1..3 && value.fingerprint.matches(Regex("[a-f0-9]{64}")) && value.fingerprint != identity.id && value.name.length in 1..32 && value.port in 1..65535 && value.hosts.size <= 16) { "Приглашение некорректно или принадлежит вам" }
        if(requireSupportedTransport) requireInvitationTransport(value)
        if(value.version >= 2) require(app.submarine.net.verifyCloudInvitation(value)) { "Подпись или ключ приглашения Диска не подтверждены" }
        if(value.version == 1 && value.signature.isNotEmpty()) require(app.submarine.net.verifyDirectInvitation(value)) { "Подпись прямого приглашения не подтверждена" }
        return value
    }
    private fun requireInvitationTransport(invite:Invitation) {
        require(invite.version!=3 || app.submarine.net.PostQuantumCloud.isSupported) {
            context.getString(app.submarine.R.string.invite_xwing_unsupported)
        }
    }
    suspend fun configureDisk(path:String,url:String)=change { state ->
        if(path.isEmpty()) state.copy(diskPath="",diskUrl="",diskHistoryCutoff=0L,
            diskHistoryContacts=emptyMap(),diskHistoryPending=emptySet())
        else state.copy(diskPath=path,diskUrl=url)
    }
    suspend fun addPeer(invite:Invitation,host:String,folderId:String?=null)=change { state ->
        val updated=withPeer(state,invite,host)
        if(folderId==null || state.contactFolders.none { it.id==folderId }) return@change updated
        updated.copy(contactFolders=updated.contactFolders.map { folder ->
            if(folder.id==folderId) folder.copy(members=folder.members+invite.fingerprint)
            else folder.copy(members=folder.members-invite.fingerprint,order=folder.order-invite.fingerprint)
        })
    }
    private fun mergeApprovedContact(state:VaultState,invite:Invitation):VaultState {
        require(app.submarine.net.verifyCloudInvitation(invite))
        val existing=state.peers.firstOrNull { it.id==invite.fingerprint } ?: return withPeer(state,invite,"")
        require(existing.signingKey==invite.signingKey) { "Ключ контакта не совпадает" }
        val postQuantum=existing.encryptionKey.isNotEmpty() &&
            app.submarine.net.PostQuantumCloud.importPublic(Base64.decode(existing.encryptionKey,Base64.DEFAULT))!=null
        return if(postQuantum && invite.version<3) state.copy(peers=state.peers.map {
            if(it.id==existing.id) it.copy(diskUrl=invite.diskUrl) else it
        }) else withPeer(state,invite,"")
    }

    private fun withPeer(state:VaultState,invite:Invitation,host:String):VaultState {
        requireInvitationTransport(invite)
        if(invite.version >= 2) require(app.submarine.net.verifyCloudInvitation(invite))
        val signedDirect=invite.version==1 && app.submarine.net.verifyDirectInvitation(invite)
        val yggKey=invite.hosts.singleOrNull { app.submarine.net.isYggNode(it) }.orEmpty().takeIf { signedDirect }.orEmpty()
        val directHost=host.takeUnless { app.submarine.net.isYggNode(it) }.orEmpty()
        val identityOnly = signedDirect && directHost.isBlank() && yggKey.isEmpty()
        if (invite.version == 1 && !identityOnly) {
            require(yggKey.isNotEmpty() && directHost.isEmpty() || directHost.isNotBlank() && directHost.length <= 253 && directHost.none { it.isWhitespace() || it in "/\\?#@" }) {
                "Введите IP-адрес или имя узла без протокола"
            }
        }
        val existing=state.peers.find { it.id==invite.fingerprint }
        if (identityOnly && existing != null) return state
        if(invite.version<3 && existing?.encryptionKey?.isNotEmpty()==true) {
            val existingKey=Base64.decode(existing.encryptionKey,Base64.DEFAULT)
            require(app.submarine.net.PostQuantumCloud.importPublic(existingKey)==null) { "Для этого контакта уже используется X-Wing" }
        }
        require(state.peers.size<CONTACT_LIMIT || existing!=null)
        val peer=(existing ?: Peer(invite.fingerprint,invite.name,directHost)).copy(name=invite.name,host=directHost,port=invite.port,diskUrl=invite.diskUrl,signingKey=invite.signingKey,encryptionKey=invite.encryptionKey,
            yggdrasilKey=yggKey.ifEmpty { existing?.yggdrasilKey.orEmpty() })
        return state.copy(peers=if(existing==null) state.peers+peer else state.peers.map { if(it.id==peer.id) peer else it })
    }
    suspend fun updateHost(peer: Peer, host: String) = addPeer(Invitation(fingerprint = peer.id, name = peer.name, hosts = listOf(host), port = peer.port), host)
    private fun append(s: VaultState, e: Event): VaultState {
        validateEvent(e)
        s.events.eventById(e.id)?.let { existing -> require(existing == e) { "Конфликт идентификаторов" }; return s }
        e.attachment?.let(attachmentVault::markReferenced)
        return s.copy(events = s.events.withEvents(listOf(e)), outbox = if (e.chatId != identity.id && e.origin == identity.id) s.outbox + e.id else s.outbox)
    }
    private suspend fun linkAttachment(text:String):Attachment? {
        if(text.startsWith("Файл без шифрования · ")) return null
        val link=firstWebLink(text) ?: return null
        val bytes=makeLinkPreview(link) ?: return null
        return withContext(Dispatchers.IO) {
            val file=Attachment(newId(),"Превью ссылки",LINK_PREVIEW_MIME,bytes.size,digest(bytes))
            files.write("file-${identity.id}-${file.id}",bytes)
            file
        }
    }
    suspend fun send(chat: String, text: String, quote: String = "", forwarded: Boolean = false, attachment: Attachment? = null, replyTo: ReplyReference? = null,shareReceipt:String?=null,radiogram:Boolean=false) = preparingSend {
        require(!radiogram || attachment==null && text.isNotBlank())
        require(text.isNotBlank() || attachment != null)
        val resolved=if(forwarded) text.trim() else state.value.snapshotMessage(text.trim())
        val message=if(radiogram) RADIOGRAM_PREFIX+resolved else resolved
        require(!radiogram || message.length<=16000)
        val outgoing=attachment ?: if(!forwarded && !radiogram) linkAttachment(message) else null
        val committed=changeShared(shareReceipt) { s -> require(chat == identity.id || s.peers.any { it.id == chat }); append(s, Event(chatId = chat, origin = identity.id, timestamp = s.nextMessageTime(chat), text = message, quote = quote.take(500), forwarded = forwarded, attachment = outgoing, replyTo = replyTo)) }
        if(committed && attachment?.isGif==true) attachmentCache.recordGifSend(listOf(attachment))
    }
    suspend fun edit(message:Message,text:String,file:Attachment?=null) {
        require(message.base.attachment?.isVideoCircle!=true)
        mutate(message,Kind.EDIT,(if(radiogramText(message.text)!=null) RADIOGRAM_PREFIX else "")+state.value.snapshotMessage(radiogramText(text)?.trim() ?: text.trim()),file?.takeIf { it!=message.base.attachment })
    }
    private fun photoPlans(files:List<Attachment>):List<String>? {
        if(files.size !in 2..10 || files.any { !it.isAlbumPhoto() }) return null
        val ratios=files.map { file ->
            val size=attachmentCache.peekPreviewDimensions(identity.id,file) ?: return null
            kotlin.math.round(size.width*100.0/size.height).toInt().coerceIn(30,300)
        }
        return ratios.indices.map { AlbumPlan(ratios,it).encode() }
    }

    suspend fun sendAlbum(chat: String, text: String, quote: String, attachments: List<Attachment>, replyTo: ReplyReference? = null,shareReceipt:String?=null) = preparingSend {
        require(attachments.size in 1..10)
        val plans=photoPlans(attachments)
        val album = if(attachments.size > 1) newId() else ""
        val committed=changeShared(shareReceipt) { initial ->
            require(chat == identity.id || initial.peers.any { it.id == chat })
            val timestamp = initial.nextMessageTime(chat)
            attachments.foldIndexed(initial) { index,s,file -> append(s,Event(chatId = chat,origin = identity.id,timestamp = timestamp+index,
                text = if(index == 0) initial.snapshotMessage(text.trim()) else "",quote = if(index == 0) quote.take(500) else "",attachment = file,albumId = album,targetAuthor=plans?.get(index).orEmpty(),replyTo = if(index == 0) replyTo else null)) }
        }
        if(committed) attachmentCache.recordGifSend(attachments)
    }
    suspend fun delete(message: Message) = mutate(message, Kind.DELETE, "")
    suspend fun recordCall(log: CallLog) = change { s -> s.copy(callHistory = (s.callHistory.filterNot { it.id == log.id }+log)) }
    internal suspend fun recordMissedCall(log:CallLog):Boolean {
        var inserted=false
        change { state ->
            if(!state.callsEnabled || state.peers.none { it.id==log.peer } || state.callHistory.any { it.id==log.id }) state
            else state.copy(callHistory=state.callHistory+log).also { inserted=true }
        }
        return inserted
    }
    suspend fun clearHistory(chat: String) = change { s ->
        s.copy(chatFavorites=s.chatFavorites-chat,unreadReactions=s.unreadReactions-chat,
            hiddenMessages=s.hiddenMessages+s.events.filter { it.chatId==chat && it.kind==Kind.MESSAGE }.map { it.id },
            callHistory=s.callHistory.filterNot { it.peer==chat })
    }
    suspend fun deleteMessages(selected: List<Message>, everyone: Boolean) {
        require(selected.isNotEmpty())
        change { initial ->
            val actual = selected.distinctBy { it.base.id }.map { item ->
                messages(initial,item.base.chatId,identity.id).firstOrNull { it.base.id == item.base.id }
                    ?: error("Сообщение уже удалено")
            }
            if(!everyone) initial.copy(hiddenMessages = initial.hiddenMessages + actual.map { it.base.id })
            else {
                require(actual.all { it.base.origin == identity.id && !it.deleted }) { "У всех можно удалить только свои сообщения" }
                actual.fold(initial) { s,message ->
                    val revision = (s.events.filter { it.chatId == message.base.chatId && it.messageId == message.base.messageId && it.origin == identity.id }.maxOfOrNull { it.revision } ?: 0) + 1
                    append(s,Event(chatId = message.base.chatId,origin = identity.id,messageId = message.base.messageId,kind = Kind.DELETE,revision = revision))
                        .copy(hiddenMessages=s.hiddenMessages+message.base.id)
                }
            }
        }
    }
    private suspend fun mutate(message: Message, kind: Kind, text: String, replacement:Attachment?=null) {
        require(message.base.origin == identity.id && !message.deleted)
        if(kind == Kind.EDIT) require(text.isNotBlank() || replacement!=null || message.base.attachment!=null)
        change { s -> val revision = (s.events.filter { it.chatId == message.base.chatId && it.messageId == message.base.messageId && it.origin == identity.id }.maxOfOrNull { it.revision } ?: 0) + 1
            val queued=append(s, Event(chatId = message.base.chatId, origin = identity.id, messageId = message.base.messageId, kind = kind, revision = revision, text = text,attachment=replacement))
            if(kind==Kind.DELETE) queued.copy(hiddenMessages=queued.hiddenMessages+message.base.id) else queued }
    }
    private fun markRead(state:VaultState,chat:String,incoming:List<Event>,manual:Boolean):VaultState {
        if(incoming.isEmpty()) return state
        val marked=state.copy(seen=state.seen+incoming.map { it.id })
        if(!manual && !state.sendReadReceipts) return marked
        val self=identity.id
        val sent=state.events.asSequence().filter {
            it.kind==Kind.READ && it.chatId==chat && it.origin==self && (!manual || it.targetAuthor==chat)
        }.mapTo(hashSetOf()) { it.messageId }
        val added=incoming.filter { sent.add(it.messageId) }.map {
            Event(chatId=chat,origin=self,messageId=it.messageId,kind=Kind.READ,targetAuthor=chat)
        }
        if(added.isEmpty()) return marked
        val ids=hashSetOf<String>()
        for(e in added) {
            validateEvent(e)
            check(ids.add(e.id))
        }
        check(state.events.none { it.id in ids })
        return marked.copy(events=state.events.withEvents(added),
            outbox=if(chat==self) state.outbox else state.outbox+added.map { it.id })
    }

    suspend fun reportRead(chat: String) = change { s ->
        require(s.peers.any { it.id == chat })
        markRead(s,chat,s.events.filter { it.chatId==chat && it.origin==chat && it.kind==Kind.MESSAGE },true)
    }

    suspend fun read(chat: String, ids: Set<String>? = null) {
        if(chat == identity.id) return
        change { state ->
            val rows=messages(state,chat,identity.id)
            val unread=if(rows is MessagePages) rows.bases.filterIndexed { i,e ->
                (ids==null || e.id in ids) && rows.unread(i,chat,state.seen)
            } else rows.filter { !it.deleted && it.base.origin==chat && it.base.id !in state.seen &&
                (ids==null || it.base.id in ids) }.map { it.base }
            markRead(state,chat,unread,false)
        }
    }
    // The marker describes the first successful publication, not the path of a later receipt.
    internal suspend fun publishedOnDisk(ids:Set<String>) = change { state ->
        val additions=ids.filter { id -> id !in state.messageRoutes && id in state.outbox &&
            state.events.eventById(id)?.kind in setOf(Kind.MESSAGE,Kind.GROUP) }
        if(additions.isEmpty()) state else state.copy(messageRoutes=state.messageRoutes+additions.associateWith { MessageRoute.DISK })
    }

    suspend fun acknowledge(event: Event,route:MessageRoute?=null) = acknowledge(listOf(event),route)

    internal suspend fun acknowledge(events:List<Event>,route:MessageRoute?) = change { state ->
        val ids=events.asSequence().map { it.id }.filter { it in state.outbox || it in state.delivered }.toSet()
        val routes=if(route==null) state.messageRoutes else state.messageRoutes+events.asSequence()
            .filter { it.id !in state.messageRoutes && (it.id in state.outbox || it.id in state.delivered) &&
                (it.kind==Kind.MESSAGE || it.kind==Kind.GROUP) }
            .associate { it.id to route }
        state.copy(outbox=state.outbox-ids,delivered=state.delivered+ids,messageRoutes=routes)
    }
    internal suspend fun acknowledgeDiskReceipts(peer:String,ids:List<String>):Boolean {
        if(ids.isEmpty() || ids.size>48 || ids.distinct().size!=ids.size || ids.any { !validId(it) }) return false
        val state=state.value
        val personal=state.peers.any { it.id==peer }
        val accepted=ids.mapNotNull { state.events.eventById(it) }.filter { event ->
            event.origin==identity.id && event.chatId==peer && (event.id in state.outbox || event.id in state.delivered) &&
                (personal || state.allowsScopedGroupEvent(identity.id,peer,event))
        }
        if(accepted.isNotEmpty()) acknowledge(accepted,MessageRoute.DISK)
        return accepted.size==ids.size
    }

    internal suspend fun receiveNickTint(peer:String,tint:NickTint) {
        change { state ->
            require(state.peers.any { it.id==peer })
            if(tint.revision>(state.nickTints[peer]?.revision ?: 0L)) state.copy(nickTints=state.nickTints+(peer to tint)) else state
        }
    }
    internal suspend fun receiveVkInvite(peer:String,invite:SharedVkInvite)=change { state ->
        if(!state.acceptVkInvites || state.peers.none { it.id==peer }) return@change state
        if(invite.revision>(state.contactVkInvites[peer]?.revision ?: 0L))
            state.copy(contactVkInvites=state.contactVkInvites+(peer to invite))
        else state
    }
    suspend fun acceptVkInvites(enabled:Boolean)=change { state ->
        state.copy(acceptVkInvites=enabled,vkInvitePreferenceSet=true,
            contactVkInvites=if(enabled) state.contactVkInvites else emptyMap())
    }
    suspend fun defaultVkInviteAcceptance()=change { state ->
        if(state.vkInvitePreferenceSet) state else state.copy(acceptVkInvites=true)
    }
    internal suspend fun selectDiskHistoryContacts(contacts:Set<String>) {
        change { state ->
            val cutoff=state.diskHistoryCutoff.takeIf { it>0 } ?: System.currentTimeMillis()
            val selected=state.peers.filter { it.id in contacts && it.diskUrl.isNotEmpty() }
            require(selected.isNotEmpty())
            state.copy(diskHistoryContacts=state.diskHistoryContacts+
                selected.associate { it.id to (state.diskHistoryContacts[it.id] ?: cutoff) },
                diskHistoryPending=selected.mapTo(mutableSetOf()) { it.id })
        }
    }

    internal suspend fun completeDiskHistoryRestore()=change { it.copy(diskHistoryPending=emptySet()) }
    internal suspend fun backupTextHistory(enabled:Boolean)=change { it.copy(backupTextHistory=enabled) }
    internal suspend fun backupSentAttachments(enabled:Boolean)=change { it.copy(backupSentAttachments=enabled) }

    internal suspend fun restoreDiskHistoryBatch(peer:String,entries:List<TextHistoryEntry>,attachmentBytes:ByteArray?=null):Int = receiveMutex.withLock {
        val self=identity.id
        val attached=if(attachmentBytes==null) null else entries.single().event.also { check(it.origin==self && it.kind!=Kind.GROUP) }
        entries.forEach { entry ->
            val event=entry.event
            validateEvent(event)
            require(event.chatId==peer && event.origin in setOf(peer,self) && (event==attached || event.isTextHistoryEvent()) && entry.time>0)
        }
        if(attached!=null) {
            val attachment=requireNotNull(attached.attachment)
            val bytes=requireNotNull(attachmentBytes)
            require(bytes.size==attachment.size && digest(bytes)==attachment.sha256)
            val existing=state.value.events.firstOrNull { it.id==attached.id }
            require(existing==null || existing==attached) { "Конфликт идентификаторов" }
            require(state.value.events.none { it.origin==self && it.attachment?.id==attachment.id && it.attachment.sha256!=attachment.sha256 })
            if(state.value.peers.any { it.id==peer } && !hasIntactVaultAttachment(self,attachment)) withContext(Dispatchers.IO) {
                files.write("file-$self-${attachment.id}",bytes)
                attachmentCache.indexMediaHeader(self,attachment,bytes)
            }
        }
        var restored=0
        change { state ->
            if(state.peers.none { it.id==peer }) return@change state
            val known=state.events.mapTo(hashSetOf()) { it.id }
            val missing=entries.filter { known.add(it.event.id) }
            val incoming=missing.filter { it.event.kind==Kind.MESSAGE && it.event.origin==peer }
            restored=missing.count { it.event.kind==Kind.MESSAGE }
            state.copy(events=state.events+missing.map { it.event },seen=state.seen+incoming.map { it.event.id },
                delivered=state.delivered+missing.filter { it.event.origin==self }.map { it.event.id },
                localTimelineTimes=state.localTimelineTimes+incoming.associate { it.event.id to it.time })
        }
        restored
    }

    suspend fun receive(peer: String, packet: Packet, historyPublishedAt:Long?=null,presencePulse:Boolean=false): IncomingEventResult = receiveMutex.withLock {
        val contact=state.value.peers.any { it.id==peer }
        if(!contact && !state.value.allowsScopedGroupEvent(identity.id,peer,packet.event)) {
            return@withLock if(packet.event==null) IncomingEventResult.ProfileOnly else IncomingEventResult.RetryLater
        }
        require(packet.version == 1 && packet.name.length in 1..32 && packet.status.length <= 80)
        if(contact && historyPublishedAt==null && packet.macros!=null) {
            receiveMacroPublication(peer,packet.macros)
            if(packet.event==null && packet.call==null && packet.data==MACRO_PUBLICATION_PACKET) return@withLock IncomingEventResult.ProfileOnly
        }
        val incoming = packet.event?.copy(chatId = peer, origin = peer)
        incoming?.let { validateEvent(it); if(it.kind == Kind.READ) require(it.targetAuthor == identity.id) }
        val previous=incoming?.let { event -> state.value.events.eventById(event.id) }
        if(previous!=null && previous!=incoming) return@withLock IncomingEventResult.IdentityConflict
        val controlAttempt=if(incoming!=null && previous==null && historyPublishedAt==null && incoming.kind==Kind.GROUP) {
            LIMITED_CONTROL_OPERATIONS.firstOrNull(incoming::isGroupWire)?.let { operation ->
                val key="$peer/$operation"
                val now=incomingClock()
                val times=incomingControlTimes.get(key) ?: ArrayDeque<Long>().also { incomingControlTimes.put(key,it) }
                while(times.firstOrNull()?.let { now-it>=60_000L }==true) times.removeFirst()
                if(times.size>=40) return@withLock IncomingEventResult.RetryLater
                times to now
            }
        } else null
        incoming?.attachment?.let { attachment ->
            if(state.value.events.eventById(incoming.id)==null) {
                require(state.value.events.none { it.origin == peer && it.attachment?.id == attachment.id && it.attachment.sha256 != attachment.sha256 }) { "Конфликт вложений" }
                val encoded = packet.data ?: error("Нет данных вложения")
                require(encoded.length <= MAX_ATTACHMENT * 4 / 3 + 8)
                val bytes = Base64.decode(encoded, Base64.NO_WRAP)
                require(bytes.size == attachment.size && digest(bytes) == attachment.sha256) { "Вложение повреждено" }
                withContext(Dispatchers.IO) {
                    val policy=state.value.attachmentStoragePolicy
                    suspend fun reclaim() {
                        attachmentCache.clear(keepGifs=true)
                        if(!policy.incomingFits(attachmentFreeBytes(),bytes.size.toLong())) {
                            mutex.withLock {
                                attachmentVault.reclaimForIncoming(state.value,
                                    (bytes.size+STORAGE_MIB-attachmentFreeBytes()).coerceAtLeast(1)) { next ->
                                    history.save(next)
                                    publishState(next)
                                }
                            }
                        }
                    }
                    if(!policy.incomingFits(attachmentFreeBytes(),bytes.size.toLong())) reclaim()
                    val key="file-${peer}-${attachment.id}"
                    try { files.write(key,bytes) }
                    catch(e:Exception) {
                        if(e is kotlinx.coroutines.CancellationException || generateSequence<Throwable>(e) { it.cause }
                                .none { (it as? android.system.ErrnoException)?.errno==android.system.OsConstants.ENOSPC ||
                                    it.message?.contains("ENOSPC",ignoreCase=true)==true }) throw e
                        reclaim()
                        files.write(key,bytes)
                    }
                    attachmentCache.indexMediaHeader(peer,attachment,bytes)
                }
                if(attachment.mime=="audio/x-submarine-voice") VoiceWaveform.embedded(bytes)?.let {attachmentCache.storeWaveform(attachment.sha256,it.pack())}
            }
        }
        require((packet.avatar?.length ?: 0) <= 65_536) { "Аватар слишком большой" }
        // Profile-only packets have no attachment. Their optional data carries the edit time
        // without adding a wire field that older clients would reject.
        val profileData=packet.data.takeIf { incoming==null && packet.call==null }
        val tint=parseNickTint(profileData)
        val statusTime=(if(tint==null) profileData else profileData?.substringAfterLast('/'))?.toLongOrNull()?.coerceIn(0,System.currentTimeMillis()) ?: 0L
        val presenceTime=statusTime.takeIf { presencePulse && historyPublishedAt==null && incoming==null &&
            packet.call==null && tint==null && it>0L } ?: 0L
        fun acceptsStatus(state:VaultState)=statusTime >= (state.statusActivity[peer] ?: 0L)
        val snapshot=state.value
        val profileChanged = snapshot.peers.any { it.id == peer && (it.name != packet.name || (acceptsStatus(snapshot) && it.status != packet.status) || (packet.avatar != null && it.avatar != packet.avatar)) }
        var result: IncomingEventResult = if(incoming==null) IncomingEventResult.ProfileOnly else IncomingEventResult.RetryLater
        if(incoming != null || profileChanged || statusTime>(snapshot.statusActivity[peer] ?: 0L) ||
            presenceTime>(snapshot.contactPresence[peer] ?: 0L) || (tint?.revision ?: 0)>(snapshot.nickTints[peer]?.revision ?: 0)) change { state ->
            if(state.peers.none { it.id==peer } && !state.allowsScopedGroupEvent(identity.id,peer,incoming)) return@change state
            val activity=if(statusTime>(state.statusActivity[peer] ?: 0L)) state.statusActivity+(peer to statusTime) else state.statusActivity
            val tints=if(tint!=null && tint.revision>(state.nickTints[peer]?.revision ?: 0)) state.nickTints+(peer to tint) else state.nickTints
            val presence=if(presenceTime>(state.contactPresence[peer] ?: 0L)) state.contactPresence+(peer to presenceTime) else state.contactPresence
            val updated=if(historyPublishedAt!=null) state else state.copy(nickTints=tints,statusActivity=activity,contactPresence=presence,
                peers=state.peers.map { if(it.id==peer) it.copy(name=packet.name,status=if(acceptsStatus(state)) packet.status else it.status,avatar=packet.avatar ?: it.avatar) else it })
            if(incoming==null) return@change updated
            val existing=state.events.eventById(incoming.id)
            if(existing!=null) {
                result=if(existing==incoming) IncomingEventResult.Duplicate(incoming.id) else IncomingEventResult.IdentityConflict
                return@change if(existing==incoming) updated else state
            }
            // A contact can deliver mesh traffic before the admin's roster arrives.
            // Leave no deduplication marker until that prerequisite is satisfied.
            if(incoming.kind==Kind.GROUP && historyPublishedAt==null) {
                val wire=codec.decodeFromString<GroupWire>(incoming.text)
                if(wire.op=="meshLine" || wire.op=="meshReaction") {
                    val group=state.groups.find { it.id==wire.group }
                    if(wire.waitsForRoster(group) || (group!=null && !group.closed &&
                        peer in group.members && !hasGroupLink(state,group,peer))) return@change state
                }
            }
            result=IncomingEventResult.Applied(incoming.id)
            val positioned=if(incoming.kind!=Kind.MESSAGE) updated
                else if(historyPublishedAt!=null) updated.copy(
                    seen=updated.seen+incoming.id,
                    localTimelineTimes=updated.localTimelineTimes+(incoming.id to minOf(incoming.timestamp,historyPublishedAt))
                ) else updated.placeIncomingMessage(incoming,System.currentTimeMillis())
            val received=append(positioned,incoming)
            if(received===positioned || historyPublishedAt!=null && incoming.kind!=Kind.GROUP) return@change received
            if(incoming.kind==Kind.REACTION && incoming.targetAuthor==identity.id)
                return@change receivedDirectReaction(positioned,received,incoming)
            if(incoming.kind==Kind.MESSAGE && incoming.attachment==null && !incoming.forwarded) {
                return@change queueMacroReply(received,peer,incoming.text,incoming.timestamp)
            }
            if(incoming.kind!=Kind.GROUP) return@change received
            val wire=codec.decodeFromString<GroupWire>(incoming.text)
            if(wire.op=="contactIntro") return@change if(historyPublishedAt==null) receiveIntroduction(received,state,peer,incoming) else received
            if(wire.op in setOf("inviteGrant","inviteRelay","inviteRelayAnswer","inviteGrantAnswer")) {
                return@change if(historyPublishedAt==null && incoming.attachment==null) receiveGroupInvitationRelay(received,peer,wire) else received
            }
            val group=state.groups.find { it.id==wire.group }
            val file=incoming.attachment
            val localEvent=if(file!=null && wire.op=="say" && group?.admin==identity.id && !group.closed && peer in group.members) {
                val copy=file.copy(id=newId())
                files.write("file-${identity.id}-${copy.id}",files.read("file-$peer-${file.id}"))
                incoming.copy(attachment=copy)
            } else incoming
            val appliedGroup=receiveGroup(received,peer,localEvent,historyPublishedAt)
            val applied=if(historyPublishedAt==null && wire.op in setOf("say","line","meshLine")) {
                val joined=appliedGroup.groups.find { it.id==wire.group && !it.invited && !it.closed }
                val lineId=if(wire.op=="say") groupLineId(incoming) else wire.line?.id
                val newLine=joined?.lines?.any { it.id==lineId && !it.system && it.author!=identity.id }==true &&
                    group?.lines?.none { it.id==lineId }==true && lineId!=null && lineId !in state.groupReadIds.orEmpty()[wire.group].orEmpty()
                if(newLine && joined!=null && lineId!=null) {
                    val retained=joined.lines.mapTo(hashSetOf()) { it.id }
                    appliedGroup.copy(groupUnread=appliedGroup.groupUnread+
                        (joined.id to (appliedGroup.groupUnread[joined.id].orEmpty().intersect(retained)+lineId)))
                } else appliedGroup
            } else if(historyPublishedAt==null) receivedGroupReaction(group,appliedGroup,peer,wire) else appliedGroup
            if(BuildConfig.GROUP_BOT && group!=null && group.admin!=identity.id) {
                if(historyPublishedAt!=null || file!=null || wire.author=="forwarded" ||
                    wire.op !in setOf("line","meshLine") || group.invited || group.closed) return@change applied
                val joined=applied.groups.find { it.id==group.id && identity.id in it.members } ?: return@change applied
                val row=joined.lines.find { it.id==wire.line?.id && !it.system && it.author!=identity.id && it.author in joined.members }
                    ?: return@change applied
                if(group.lines.any { it.id==row.id }) return@change applied
                return@change queueMacroReply(applied,joined.id,row.text,minOf(row.time,incoming.timestamp),joined)
            }
            if(historyPublishedAt!=null || wire.op !in setOf("say","meshLine") || file!=null || wire.author=="forwarded") return@change applied
            val managed=applied.groups.find { it.id==wire.group && it.admin==identity.id && !it.closed } ?: return@change applied
            val lineId=if(wire.op=="meshLine") wire.line?.id else groupLineId(incoming)
            val text=managed.lines.firstOrNull { it.id==lineId && it.author==peer }?.text ?: return@change applied
            queueMacroReply(applied,managed.id,text,incoming.timestamp,managed)
        }
        if(result is IncomingEventResult.Applied) controlAttempt?.let { (times, now) -> times.addLast(now) }
        result
    }

    private fun receivedDirectReaction(before:VaultState,after:VaultState,event:Event):VaultState {
        val authored=before.events.any { it.chatId==event.chatId && it.messageId==event.messageId && it.origin==identity.id &&
            it.kind==Kind.MESSAGE && it.id !in before.hiddenMessages }
        if(!authored || before.events.any { it.chatId==event.chatId && it.messageId==event.messageId &&
            it.origin==identity.id && it.kind==Kind.DELETE }) return after
        val previous=before.events.asSequence().filter { it.kind==Kind.REACTION && it.chatId==event.chatId &&
            it.messageId==event.messageId && it.origin==event.origin && it.targetAuthor==identity.id }
            .maxWithOrNull(compareBy<Event> { it.revision }.thenBy { it.id })
        if(previous!=null && (previous.revision>event.revision ||
            previous.revision==event.revision && previous.id>=event.id)) return after
        return after.withReactionUpdate(event.chatId,event.messageId,event.origin,previous?.reactionSelection(),event.reactionSelection())
    }

    private fun receivedGroupReaction(before:SubGroup?,after:VaultState,peer:String,wire:GroupWire):VaultState {
        val message=when(wire.op) {
            "mark" -> wire.line?.id ?: return after
            "react","meshReaction" -> wire.author
            else -> return after
        }
        val actor=if(wire.op=="mark") wire.author else peer
        if(actor==identity.id) return after
        val group=after.groups.firstOrNull { it.id==wire.group && !it.invited && !it.closed } ?: return after
        if(message in group.hiddenLines || group.lines.none { it.id==message && it.author==identity.id && !it.system }) return after
        return after.withReactionUpdate(group.id,message,actor,before?.reactions?.get(message)?.get(actor),
            group.reactions[message]?.get(actor))
    }
    internal suspend fun receiveMacroPublication(peer:String,publication:MacroPublication) {
        val snapshot=state.value
        val now=System.currentTimeMillis()
        if(snapshot.acceptMacroPublication(peer,identity.id,publication,now)==snapshot) return
        change { it.acceptMacroPublication(peer,identity.id,publication,now) }
    }

    suspend fun peerProfile(peer: String, name: String, status: String, avatar: String = "") {
        require(name.length in 1..32 && status.length <= 80 && avatar.length <= 65_536)
        val current = state.value.peers.find { it.id == peer } ?: return
        if(current.name != name || current.status != status || current.avatar != avatar) change { it.copy(peers = it.peers.map { p -> if(p.id == peer) p.copy(name = name, status = status, avatar = avatar) else p }) }
    }
    suspend fun importFile(uri: Uri): Attachment = importFile(uri) {}

    private suspend fun importFile(uri:Uri,onStored:(Attachment)->Unit):Attachment = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        var name = "Вложение"
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if(cursor.moveToFirst()) { name = cursor.getString(0).orEmpty().take(180).ifBlank { "Вложение" }; if(!cursor.isNull(1)) if(cursor.getLong(1) > MAX_ATTACHMENT) throw AttachmentTooLarge(uri,name) }
        }
        val bytes = resolver.openInputStream(uri)?.use { input -> val output = java.io.ByteArrayOutputStream(); val buffer = ByteArray(16_384); while(true) { coroutineContext.ensureActive(); val n = input.read(buffer); if(n < 0) break; if(output.size() + n > MAX_ATTACHMENT) throw AttachmentTooLarge(uri,name); output.write(buffer,0,n) }; output.toByteArray() } ?: error("Файл недоступен")
        require(bytes.isNotEmpty()) { "Пустой файл" }
        val header=if(bytes.size>=6) String(bytes,0,6,Charsets.US_ASCII) else ""
        val mime=if(header=="GIF89a" || header=="GIF87a") "image/gif" else resolver.getType(uri)?.take(100) ?: "application/octet-stream"
        val item = Attachment(newId(), name, mime, bytes.size, digest(bytes))
        attachmentCache.indexMediaHeader(identity.id,item,bytes)
        files.write("file-${identity.id}-${item.id}", bytes)
        onStored(item)
        item
    }
    internal suspend fun sendShared(chat:String,text:String,uris:List<Uri>,receipt:String,onImported:(Int)->Unit) {
        val current=state.value
        if(receipt in current.shareReceipts) return
        require(validId(receipt) && uris.size<=10 && (text.isNotBlank() || uris.isNotEmpty()))
        require(uris.all { it.scheme=="content" && it.authority!=null })
        val profile=identity.id
        val imported=mutableListOf<Attachment>()
        try {
            for(uri in uris) {
                importFile(uri) { imported+=it }
                onImported(imported.size)
            }
            require(profile==identity.id && state.value.profileComplete)
            if(current.groups.any { it.id==chat }) sendGroup(chat,text,imported,shareReceipt=receipt)
            else if(imported.isEmpty()) send(chat,text,shareReceipt=receipt)
            else sendAlbum(chat,text,"",imported,shareReceipt=receipt)
        } finally {
            withContext(NonCancellable+Dispatchers.IO) {
                val latest=state.value
                imported.forEach { file ->
                    if(latest.events.none { it.attachment?.id==file.id } &&
                        latest.groups.none { group -> group.lines.any { it.attachment?.id==file.id } })
                        files.delete("file-$profile-${file.id}")
                }
            }
        }
    }
    internal fun persistentOriginalsAllowed():Boolean {
        if(!state.value.cacheDecryptedAttachments) return false
        val app=context.applicationContext as? app.submarine.SubmarineApp ?: return true
        if(app.repository!==this) return true
        val lock=app.appLock.state.value
        return lock.ready && !lock.enabled
    }

    suspend fun attachmentBytes(author: String, attachment: Attachment): ByteArray = withContext(Dispatchers.IO) {
        if(!persistentOriginalsAllowed())
            return@withContext attachmentVault.read(author,attachment)
        try {
            attachmentCache.original(author,attachment,{ state.value.attachmentCacheRetentionHours },
                ::persistentOriginalsAllowed) {
                    attachmentVault.readLocal(author,attachment) ?: error("Локальная копия вложения недоступна")
                }
        } catch(e:kotlinx.coroutines.CancellationException) { throw e }
        catch(_:Exception) { attachmentVault.read(author,attachment) }
    }
    internal suspend fun localAttachmentBytes(author:String,attachment:Attachment):ByteArray = withContext(Dispatchers.IO) {
        attachmentVault.readLocal(author,attachment) ?: error("Локальная копия вложения недоступна")
    }

    internal suspend fun hasIntactVaultAttachment(author:String,attachment:Attachment):Boolean = withContext(Dispatchers.IO) {
        attachmentVault.readLocal(author,attachment,touch=false)!=null
    }
    suspend fun cancelOutgoing(id:String) = change { s ->
        val event=s.events.find { it.id==id && it.origin==identity.id && it.kind==Kind.MESSAGE && it.id in s.outbox } ?: return@change s
        val ids=s.events.filter { it.origin==identity.id && it.chatId==event.chatId && it.messageId==event.messageId && it.id in s.outbox }.map { it.id }.toSet()
        val remaining=s.copy(events=s.events.filterNot { it.id in ids },outbox=s.outbox.filterNot { it in ids })
        val plan=event.photoPlan() ?: return@change remaining
        val cancellation=AlbumCancellation(event.albumId,plan.position)
        append(remaining,Event(chatId=event.chatId,origin=identity.id,messageId=event.messageId,
            kind=Kind.DELETE,revision=1,targetAuthor=cancellation.encode()))
    }
    internal suspend fun cancelGroupAttachment(groupId:String,lineId:String,ids:Set<String>) = change { state ->
        val group=state.groups.find { it.id==groupId } ?: return@change state
        if(group.lines.none { it.id==lineId && it.author==identity.id && it.attachment!=null } ||
            !state.outbox.containsAll(ids) ||
            groupLinePackets(state.events,groupId,identity.id)[lineId]?.toSet()!=ids) return@change state
        val part=group.lines.first { it.id==lineId }.album
        val updated=group.copy(lines=group.lines.filterNot { it.id==lineId },pendingLineIds=group.pendingLineIds-lineId,
            directLines=group.directLines-lineId)
        val remaining=putGroup(state.copy(events=state.events.filterNot { it.id in ids },outbox=state.outbox.filterNot { it in ids }),updated)
        if(part==null || part.layout.isEmpty()) return@change remaining
        val cancellation=AlbumCancellation(part.id,part.position)
        val wire=GroupWire("albumCancel",groupId,cancellation.encode(),author=identity.id)
        if(group.noAdminRelay) {
            val targets=(group.members-identity.id).filter { hasGroupLink(state,group,it) }
            return@change broadcastGroupEvent(putGroup(remaining,updated.cancelPhoto(identity.id,cancellation)),
                targets,wire.copy(op="meshAlbumCancel"))
        }
        if(group.admin==identity.id) adminAction(remaining,updated,identity.id,wire)
        else groupSend(putGroup(remaining,updated.cancelPhoto(identity.id,cancellation)),group.admin,wire)
    }
    suspend fun forward(message:Message,chat:String)=forward(listOf(message),chat)
    suspend fun forward(selected:List<Message>,chat:String) = attachmentVault.protect {
        require(selected.size in 1..20)
        // A visible message may have been offloaded. Restore before entering the repository writer.
        selected.forEach { message ->
            message.base.attachment?.let { attachment ->
                if(attachmentVault.readLocal(message.base.origin,attachment,touch=false)==null)
                    attachmentVault.read(message.base.origin,attachment)
            }
        }
        change { initial ->
        require(selected.size in 1..20) { "Можно переслать до 20 сообщений" }
        val destination=initial.groups.find { it.id==chat && !it.closed && identity.id in it.members }
        require(destination!=null || chat==identity.id || initial.peers.any { it.id==chat })
        val source=selected.first().base.chatId
        require(selected.all { it.base.chatId==source })
        val ids=selected.mapTo(hashSetOf()) {it.base.id}
        val sourceGroup=initial.groups.find { it.id==source && !it.closed && identity.id in it.members }
        val ordered=sourceGroup?.let { groupTimelineRows(it.lines).flatten().filter { line -> line.id in ids }.map { line -> line.asMessage(it) } }
            ?: messages(initial,source,identity.id).filter {it.base.id in ids}
        require(ordered.size==selected.size && ordered.none {it.deleted}) {"Выбранное сообщение уже удалено"}
        require(destination==null || ordered.none {contactCard(it.text)!=null}) {
            "Карточки контактов можно пересылать только в личные чаты"
        }
        val timestamp=initial.nextMessageTime(chat)
        val albums=mutableMapOf<Pair<String,String>,String>()
        val sourceAuthors=sourceGroup?.lines?.associate { it.id to it.author }.orEmpty()
        fun albumKey(message:Message) = (sourceAuthors[message.base.id] ?: message.base.origin) to message.base.albumId
        val groupAlbums=if(destination==null) emptyMap() else ordered.filter { it.base.albumId.isNotEmpty() && it.base.attachment.isAlbumPhoto() }
            .groupingBy(::albumKey).eachCount()
        val albumPositions=mutableMapOf<String,Int>()
        val createdFiles=mutableListOf<String>()
        try {
            ordered.foldIndexed(initial) { index,state,message ->
                val file=message.base.attachment?.let { original ->
                    val bytes=attachmentVault.readLocal(message.base.origin,original) ?: error("Вложение недоступно")
                    require(bytes.size==original.size && digest(bytes)==original.sha256) {"Вложение повреждено"}
                    original.copy(id=newId()).also { copy ->
                        val key="file-${identity.id}-${copy.id}"
                        createdFiles.add(key)
                        files.write(key,bytes)
                    }
                }
                val key=albumKey(message)
                val album=message.base.albumId.takeIf {it.isNotEmpty()}?.let {albums.getOrPut(key){newId()}}.orEmpty()
                if(destination==null) append(state,Event(chatId=chat,origin=identity.id,timestamp=timestamp+index,text=message.text,forwarded=true,attachment=file,albumId=album))
                else {
                    require(message.text.length<=3000) {"Текст превышает лимит группы в 3000 символов"}
                    val members=if(file.isAlbumPhoto() && (groupAlbums[key] ?: 0)>1) {
                        val position=albumPositions.getOrDefault(album,0)
                        albumPositions[album]=position+1
                        setOf(GroupAlbumPart(album,position).wireToken())
                    } else emptySet()
                    val wire=GroupWire("say",chat,message.text,members=members,author="forwarded")
                    enqueueGroupMessage(state,state.groups.first { it.id==chat },wire,file)
                }
            }
        } catch(e:Exception) {
            createdFiles.forEach {files.delete(it)}
            throw e
        }
        }
    }
    suspend fun setCallsEnabled(enabled:Boolean)=change { it.copy(callsEnabled=enabled) }
    suspend fun videoShortcut(value:Boolean)=change { it.copy(videoShortcut=value) }
    suspend fun answerWithCamera(value:Boolean)=change { it.copy(answerWithCamera=value) }
    suspend fun voiceStartVibration(value:Boolean)=change { it.copy(voiceStartVibration=value) }
    suspend fun autoNextAudio(value:Boolean)=change { it.copy(autoNextAudio=value, repeatAudio=!value && it.repeatAudio) }
    suspend fun repeatAudio(value:Boolean)=change { it.copy(repeatAudio=value, autoNextAudio=!value && it.autoNextAudio) }
    suspend fun originAudioPlayer(value:Boolean)=change { it.copy(originAudioPlayer=value) }
    suspend fun originCaption(value:OriginCaption)=change { it.copy(originCaption=value) }
    suspend fun voiceMessages(value:Boolean)=change { it.copy(voiceMessages=value) }
    suspend fun videoCircles(value:Boolean)=change { it.copy(videoCircles=value) }
    suspend fun holdVideoCircle(value:Boolean)=change { it.copy(holdVideoCircle=value) }
    suspend fun loopHistoryMedia(value:Boolean)=change { it.copy(loopHistoryMedia=value) }
    suspend fun tapSwitchRecordingMode(value:Boolean)=change { it.copy(tapSwitchRecordingMode=value) }
    suspend fun videoPorthole(value:VideoPortholeStyle)=change { it.copy(videoPorthole=value) }
    suspend fun circleBubbles(value: CircleBubbles) = change { it.copy(circleBubbles = value) }
    suspend fun holidayAppearance(update: (HolidayAppearance) -> HolidayAppearance) = change { it.copy(holiday = update(it.holiday)) }
    suspend fun interfaceBlurEnabled(enabled: Boolean) = change { it.copy(interfaceBlurEnabled=enabled) }
    suspend fun glassStyle(style: GlassStyle) = change { it.copy(glassStyle=style) }
    suspend fun glassOutline(enabled:Boolean) = change { it.copy(glassOutline=enabled) }
    suspend fun glassHighlight(highlight:GlassHighlight) = change { it.copy(glassOutline=true,glassHighlight=highlight) }
    suspend fun blurMessageBubbles(enabled: Boolean) = change { it.copy(blurMessageBubbles=enabled) }
    suspend fun interfaceBlur(radius: Float) = change {
        require(radius.isFinite())
        it.copy(interfaceBlur=radius.coerceIn(0f,24f))
    }
    internal suspend fun importVideoCircle(file:java.io.File):Attachment=withContext(Dispatchers.IO) {
        require(file.length() in 1..MAX_ATTACHMENT.toLong()) { "Видеокружок превышает $MAX_ATTACHMENT_MIB МБ" }
        val bytes=file.readBytes()
        val item=Attachment(newId(),"Видеокружок.mp4",VIDEO_CIRCLE_MIME,bytes.size,digest(bytes))
        files.write("file-${identity.id}-${item.id}",bytes)
        item
    }
    internal suspend fun importVoice(file:java.io.File,wave:VoiceWaveform?=null):Attachment=withContext(Dispatchers.IO) {
        require(file.length() in 1..MAX_ATTACHMENT.toLong())
        val raw=file.readBytes()
        val bytes=wave?.attachTo(raw) ?: raw
        val item=Attachment(newId(),"Голосовое.m4a","audio/x-submarine-voice",bytes.size,digest(bytes))
        files.write("file-${identity.id}-${item.id}",bytes)
        if(wave!=null) attachmentCache.storeWaveform(item.sha256,wave.pack())
        item
    }
}
