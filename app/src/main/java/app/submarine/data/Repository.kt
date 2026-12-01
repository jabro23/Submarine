package app.submarine.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import app.submarine.core.*
import app.submarine.net.Identity
import app.submarine.net.digest
import app.submarine.net.LINK_PREVIEW_MIME
import app.submarine.net.firstWebLink
import app.submarine.net.makeLinkPreview
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import java.net.NetworkInterface

class Repository(private val context: Context, identity: Identity = Identity()) {
    val attachmentCache by lazy { AttachmentCache(context) }
    @Volatile var identity:Identity=identity
        private set
    private var crypto:app.submarine.net.CloudCrypto?=null
    val cloudCrypto:app.submarine.net.CloudCrypto
        @Synchronized get() = crypto ?: app.submarine.net.CloudCrypto(context,identity).also {crypto=it}
    private val files = EncryptedFiles(context)
    private val mutex = Mutex()
    private val receiveMutex = Mutex()
    private val mutable = MutableStateFlow(VaultState())
    val state = mutable.asStateFlow()
    val ready = MutableStateFlow(false)
    val failure = MutableStateFlow<String?>(null)
    suspend fun load() = withContext(Dispatchers.IO) {
        try { mutex.withLock {
            if(files.exists("profile-install")) installProfile(codec.decodeFromString<TransferProfile>(files.read("profile-install").toString(Charsets.UTF_8)))
            if(files.exists("profile-signer")) identity=Identity(restored=app.submarine.net.TransferSigner(codec.decodeFromString(files.read("profile-signer").toString(Charsets.UTF_8))))
            val saved=if(files.exists("history")) codec.decodeFromString<VaultState>(files.read("history").toString(Charsets.UTF_8)) else VaultState(profileComplete=false)
            mutable.value=if(saved.alignMessageTextRight || (!saved.acceptVkInvites && saved.contactVkInvites.isNotEmpty())) {
                saved.copy(alignMessageTextRight=false,contactVkInvites=if(saved.acceptVkInvites) saved.contactVkInvites else emptyMap()).also { files.write("history",codec.encodeToString(it).toByteArray()) }
            } else saved
            ready.value=true
        } }
        catch (_: Exception) { failure.value = "Не удалось открыть защищённую историю. Данные сохранены; автоматический сброс отключён." }
    }
    private suspend fun change(block: (VaultState) -> VaultState) = withContext(Dispatchers.IO) {
        check(ready.value) { "Хранилище ещё не открыто" }
        mutex.withLock { val current = mutable.value; val next = block(current); if(next != current) { files.write("history", codec.encodeToString(next).toByteArray()); mutable.value = next } }
    }
    suspend fun checkUpdatesOnLaunch(enabled: Boolean) = change { it.copy(checkUpdatesOnLaunch = enabled) }
    suspend fun showActivity(enabled:Boolean)=change { it.copy(showActivity=enabled) }
    suspend fun bubbleStyle(style:BubbleStyle)=change { it.copy(bubbleStyle=style) }
    suspend fun showEachMessageTime(enabled:Boolean)=change { it.copy(showEachMessageTime=enabled) }
    suspend fun mergeMinuteMessages(enabled:Boolean)=change { it.copy(mergeMinuteMessages=enabled) }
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
        val attachment=Attachment(newId(),"Анимация.gif","image/gif",bytes.size,hash)
        files.write("file-${identity.id}-${attachment.id}",bytes)
        attachment
    }
    suspend fun setCallRecordingEnabled(enabled:Boolean)=change { it.copy(callRecordingEnabled=enabled) }
    suspend fun incomingVideoSpeaker(enabled:Boolean)=change { it.copy(incomingVideoSpeaker=enabled) }
    suspend fun experimentalVideo(enabled:Boolean)=change {it.copy(experimentalVideo=enabled)}
    suspend fun deliveryMode(mode:String)=change { require(mode in listOf("Расширенный","Пузырьки","Галочки")); it.copy(deliveryMode=mode) }
    suspend fun renamePeer(id:String, alias:String) = change { state ->
        val name=alias.trim()
        require(name.length<=64 && state.peers.any { it.id==id })
        state.copy(peers=state.peers.map { if(it.id==id) it.copy(localName=name) else it })
    }
    suspend fun setShowSavedChat(show:Boolean)=change { it.copy(showSavedChat=show) }
    suspend fun setPinShortcut(enabled:Boolean)=change { it.copy(pinShortcut=enabled) }
    suspend fun setExtraQuickActions(enabled:Boolean)=change { it.copy(extraQuickActions=enabled) }
    suspend fun orderChats(keys:List<String>)=change { s ->
        val visible=s.groups.filterNot { it.closed }.map { "group-"+it.id } + s.peers.map { it.id }
        s.copy(chatOrder=orderedChatKeys(visible,keys))
    }
    suspend fun react(message:Message,emoji:String)=change { s ->
        require(emoji in reactionChoices)
        val e=message.base
        val previous=s.events.filter { it.kind==Kind.REACTION && it.chatId==e.chatId && it.origin==identity.id && it.targetAuthor==e.origin && it.messageId==e.messageId }.maxByOrNull { it.revision }
        val next=toggleReaction(previous?.reactionSelection(),emoji)
        append(s,Event(chatId=e.chatId,origin=identity.id,kind=Kind.REACTION,targetAuthor=e.origin,messageId=e.messageId,revision=(previous?.revision?:0)+1,text=next.substringAfterLast(' '),quote=if(' ' in next) next else ""))
    }
    private fun putGroup(s:VaultState,g:SubGroup)=s.copy(groups=s.groups.filterNot { it.id==g.id }+g)
    private fun groupSend(s:VaultState,to:String,w:GroupWire,file:Attachment?=null):VaultState {
        require(s.peers.any { it.id==to })
        val event=Event(chatId=to,origin=identity.id,kind=Kind.GROUP,attachment=file,text=codec.encodeToString(GroupWire.serializer(),w))
        val queued=append(s,event)
        if(w.op!="say" && w.op!="leave") return queued
        val group=s.groups.first { it.id==w.group }
        require(to==group.admin && identity.id in group.members)
        if(w.op=="leave") return putGroup(queued,group.copy(closed=true,members=group.members-identity.id))
        val line=GroupLine(groupLineId(event),identity.id,s.name,w.value,event.timestamp,file)
        val quoted=group.lines.firstOrNull { it.id==w.author }
        val lines=(group.lines+line).takeLast(2000)
        return putGroup(queued,group.copy(lines=lines,pendingLineIds=(group.pendingLineIds+line.id).intersect(lines.map { it.id }.toSet()),
            forwardedLines=if(w.author=="forwarded") group.forwardedLines+line.id else group.forwardedLines,
            replies=if(quoted==null) group.replies else group.replies+(line.id to ReplyReference(quoted.id,quoted.author,quoted.text.take(500),quoted.attachment?.name.orEmpty()))))
    }
    private fun groupLineId(event:Event)=java.util.UUID.nameUUIDFromBytes((event.origin+"/"+event.id).toByteArray(Charsets.UTF_8)).toString()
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
        require(title.trim().length in 1..64 && targets.size in 1..32)
        val g=SubGroup(newId(),identity.id,title.trim(),setOf(identity.id),targets)
        targets.fold(putGroup(s,g)) { acc,to-> append(groupSend(acc,to,GroupWire("invite",g.id,g.title)),Event(chatId=to,origin=identity.id,kind=Kind.MESSAGE,text="Приглашение в группу · "+g.title+"\nsubmarine://group/"+g.id)) }
    }
    suspend fun groupAction(id:String,op:String,value:String="",target:String="")=change { s ->
        val g=s.groups.first { it.id==id }; check(!g.closed)
        val w=GroupWire(op,id,value,author=target)
        if(identity.id==g.admin) adminAction(s,g,identity.id,w) else {
            require(op in setOf("join","leave","say","react","editLine","removeLine","pin"))
            groupSend(s,g.admin,w)
        }
    }
    suspend fun removeGroupLines(id:String,ids:Set<String>,everyone:Boolean=true)=change { s ->
        val g=s.groups.first { it.id==id }
        require(!g.closed && identity.id in g.members)
        if(!everyone) putGroup(s,g.copy(hiddenLines=g.hiddenLines+ids))
        else {
            val targets=g.lines.filter { it.id in ids }
            require(targets.all { it.author==identity.id })
            targets.fold(s) { acc,line ->
                val wire=GroupWire("removeLine",id,author=line.id)
                if(g.admin==identity.id) adminAction(acc,acc.groups.first {it.id==id},identity.id,wire) else groupSend(acc,g.admin,wire)
            }
        }
    }
    suspend fun sendGroup(id:String,text:String,attachments:List<Attachment>,replyTo:String?=null) {
        val outgoing=if(attachments.isEmpty()) listOfNotNull(linkAttachment(text)) else attachments
        change { state ->
        val group=state.groups.first { it.id==id }
        require(!group.closed && identity.id in group.members && text.length<=3000 && (text.isNotBlank() || attachments.isNotEmpty()))
        val parts:List<Attachment?> = outgoing.ifEmpty { listOf(null) }
        parts.foldIndexed(state) { index,current,file ->
            val packet=GroupWire("say",id,if(index==0) text else "",author=if(index==0) replyTo.orEmpty() else "")
            if(identity.id==group.admin) adminAction(current,current.groups.first { it.id==id },identity.id,packet,file)
            else groupSend(current,group.admin,packet,file)
        }
    }
    }
    private fun adminAction(s:VaultState,g:SubGroup,actor:String,w:GroupWire,file:Attachment?=null,lineId:String?=null):VaultState {
        if(g.closed) return s
        var next=g
        val v=g.version+1
        var event=w.copy(version=v)
        val recipients=when(w.op) {
            "join" -> { if(actor !in g.pending) return s; next=g.copy(pending=g.pending-actor,members=g.members+actor); event=GroupWire("roster",g.id,value=g.status,members=next.members,version=v); next.members }
            "leave","kick" -> {
                val who=if(w.op=="kick") {if(actor!=g.admin) return s; w.value} else actor
                if(who==g.admin || who !in g.members) return s
                next=g.copy(members=g.members-who); event=GroupWire("roster",g.id,value=g.status,members=next.members,version=v); g.members
            }
            "delete" -> { if(actor!=g.admin) return s; next=g.copy(closed=true,lines=emptyList(),reactions=emptyMap()); g.members+g.pending }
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
                val line=GroupLine(lineId ?: newId(),actor,if(actor==identity.id) s.name else s.peers.first { it.id==actor }.name,w.value,System.currentTimeMillis(),file)
                val original=g.lines.find {it.id==w.author}
                val reference=original?.let {ReplyReference(it.id,it.author,it.text.take(500),it.attachment?.name.orEmpty())}
                event=GroupWire("line",g.id,value=reference?.let {codec.encodeToString(it)}.orEmpty(),line=line,version=v,author=w.author); next=g.copy(replies=if(reference==null) g.replies else g.replies+(line.id to reference),lines=(g.lines+line).takeLast(2000),forwardedLines=if(w.author=="forwarded") g.forwardedLines+line.id else g.forwardedLines); g.members
            }
            "pin" -> {
                val active=w.value.toBooleanStrictOrNull() ?: return s
                if(actor !in g.members || g.lines.none { it.id==w.author }) return s
                next=g.copy(pins=g.pins+(w.author to PinMark(active,v,actor)))
                event=w.copy(op="pinState",version=v)
                g.members
            }
            "react" -> {
                if(actor !in g.members || w.value !in reactionChoices || g.lines.none { it.id==w.author }) return s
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
                if(w.op=="editLine" && (w.value.length>3000 || (w.value.isBlank() && line.attachment==null))) return s
                next=changeGroupLine(g,line.id,GroupLineChange(v,w.value.takeIf { w.op=="editLine" }))
                g.members
            }
            else -> return s
        }
        val result = (recipients-identity.id).filter { id->s.peers.any { it.id==id } }.fold(putGroup(s,next.copy(version=v))) { acc,id->groupSend(acc,id,event,if(event.op=="line" || event.op=="wallpaper") file else null) }
        if(w.op!="join") return result
        var joined=if(next.wallpaper!=null) groupSend(result,actor,GroupWire("wallpaper",g.id,version=next.wallpaperVersion),next.wallpaper) else result
        for(line in next.lines) {
            val pin=next.pins[line.id]?.takeIf { it.active } ?: continue
            val label=if(line.id in next.forwardedLines) "forwarded" else ""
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
    private fun receiveGroup(s:VaultState,peer:String,e:Event):VaultState {
        val w=codec.decodeFromString(GroupWire.serializer(),e.text); require(validId(w.group))
        if(w.op=="directPin") {
            val active=w.value.toBooleanStrictOrNull() ?: return s
            if(w.version !in 1 until Long.MAX_VALUE-1) return s
            return directPin(s,peer,w.group,PinMark(active,w.version,peer))
        }
        val g=s.groups.firstOrNull { it.id==w.group }
        if(g==null) {
            if(w.op!="invite" || w.value.length !in 1..64) return s
            val invited=putGroup(s,SubGroup(w.group,peer,w.value,setOf(peer),invited=true))
            return s.events.asSequence().filter { it.kind==Kind.GROUP && it.origin==peer && it.id!=e.id }
                .filter { val pending=codec.decodeFromString<GroupWire>(it.text); pending.group==w.group && pending.op!="invite" }
                .fold(invited) { acc,event -> receiveGroup(acc,peer,event) }
        }
        if(g.closed) return s
        if(g.admin==identity.id) return adminAction(s,g,peer,w,if(w.op=="say") e.attachment else null,groupLineId(e))
        if(peer!=g.admin) return s
        return when(w.op) {
            "wallpaper" -> if(w.version>g.wallpaperVersion && (e.attachment==null || e.attachment.mime=="image/jpeg")) putGroup(s,g.copy(wallpaper=e.attachment,wallpaperVersion=w.version)) else s
            "status" -> if(w.version>g.statusVersion && w.value.length<=80) putGroup(s,g.copy(status=w.value,statusVersion=w.version)) else s
            "roster" -> if(w.version<=g.version) s else putGroup(s,g.copy(status=if(w.version>=g.statusVersion) w.value.take(80) else g.status,statusVersion=maxOf(w.version,g.statusVersion),members=w.members,invited=false,closed=identity.id !in w.members,version=w.version))
            "delete" -> putGroup(s,g.copy(closed=true,lines=emptyList(),reactions=emptyMap()))
            "editLine","removeLine" -> putGroup(s,changeGroupLine(g,w.author,GroupLineChange(w.version,w.value.takeIf { w.op=="editLine" })))
            "line" -> w.line?.takeIf { validId(it.id) && it.attachment==e.attachment && it.text.length<=3000 && (it.id in g.pendingLineIds || g.lines.none { l->l.id==it.id }) }?.let {
                val reference=if(validId(w.author) && w.value.isNotEmpty()) runCatching {codec.decodeFromString<ReplyReference>(w.value)}.getOrNull() else null
                val pending=if(it.author!=identity.id) null else g.lines.firstOrNull { line -> line.id==it.id && line.id in g.pendingLineIds }
                    ?: g.lines.firstOrNull { line -> line.id in g.pendingLineIds && line.text==it.text && line.attachment==it.attachment &&
                        (line.id in g.forwardedLines)==(w.author=="forwarded") && g.replies[line.id]?.messageId==reference?.messageId }
                val oldId=pending?.id ?: it.id
                val change=g.lineChanges[it.id]
                val lines=g.lines.filterNot { line -> line.id==oldId } + if(change!=null && change.text==null) emptyList() else listOf(it.copy(text=change?.text ?: it.text))
                putGroup(s,g.copy(pendingLineIds=g.pendingLineIds-oldId,replies=(g.replies-oldId)+(reference?.let { ref -> mapOf(it.id to ref) } ?: emptyMap()),
                    forwardedLines=(g.forwardedLines-oldId)+if(w.author=="forwarded") setOf(it.id) else emptySet(),
                    hiddenLines=if(oldId in g.hiddenLines) g.hiddenLines-oldId+it.id else g.hiddenLines,lines=lines.sortedBy { l->l.time }.takeLast(2000)))
            }?:s
            "pinState" -> {
                val active=w.value.toBooleanStrictOrNull() ?: return s
                if(!validId(w.author) || w.version <= (g.pins[w.author]?.order ?: 0)) s
                else putGroup(s,g.copy(pins=g.pins+(w.author to PinMark(active,w.version,peer))))
            }
            "mark" -> { val id=w.line?.id?:return s; val key=id+"/"+w.author; if(w.version <= (g.reactionVersions[key]?:0L)) return s; val selection=if(w.members.isEmpty()) w.value else w.members.filter { it in reactionChoices }.joinToString(" "); val old=g.reactions[id].orEmpty(); putGroup(s,g.copy(reactionVersions=g.reactionVersions+(key to w.version),reactions=g.reactions+(id to if(selection.isEmpty()) old-w.author else old+(w.author to selection)))) }
            else -> s
        }
    }
    suspend fun profile(name: String, status: String) {
        require(name.trim().length in 1..32 && status.length <= 80)
        change { state ->
            val activity=if(status==state.status) state.statusActivity else
                state.statusActivity+(identity.id to System.currentTimeMillis())
            state.copy(name=name.trim(),status=status,statusActivity=activity)
        }
    }
    internal suspend fun avatarImage(uri:Uri?):String = if(uri == null) "" else withContext(Dispatchers.IO) {
            val bitmap = android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(context.contentResolver,uri)) { decoder,info,_ ->
                val ratio = minOf(1f,192f/maxOf(info.size.width,info.size.height))
                decoder.setTargetSize(maxOf(1,(info.size.width*ratio).toInt()),maxOf(1,(info.size.height*ratio).toInt()))
                decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
            }
            try {
                val output = java.io.ByteArrayOutputStream()
                var quality = 75
                do { output.reset(); bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG,quality,output); quality -= 15 } while(output.size() > 8500 && quality >= 15)
                val encoded = Base64.encodeToString(output.toByteArray(),Base64.NO_WRAP)
                require(encoded.length <= 12_000) { "Фото слишком сложное. Выберите другое изображение." }
                encoded
            } finally { bitmap.recycle() }
        }
    suspend fun setAvatar(uri:Uri?) {
        val avatar=avatarImage(uri)
        change { it.copy(avatar = avatar) }
    }
    suspend fun finishProfile(name:String,status:String,photo:Uri?) {
        require(name.trim().length in 1..32 && status.length<=80)
        val avatar=avatarImage(photo)
        change { check(!it.profileComplete);it.copy(name=name.trim(),status=status.trim(),avatar=avatar,profileComplete=true) }
    }
    suspend fun exportProfile(uri:Uri,password:CharArray)=withContext(Dispatchers.IO) {
        try {
            val profile=mutex.withLock {
                val s=mutable.value
                check(ready.value && s.profileComplete)
                cloudCrypto.publicKey()
                TransferProfile(identity.transferable(),files.read("cloud-key-v1"),s.name,s.status,s.avatar,s.peers.map {it.copy(avatar="")},s.diskPath,s.diskUrl)
            }
            checkNotNull(context.contentResolver.openOutputStream(uri,"wt")) {"Не удалось открыть файл для записи"}.use { ProfileArchive.write(profile,password,it) }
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
        require(p.name.trim().length in 1..32 && p.status.length<=80 && p.avatar.length<=65_536 && p.contacts.size<=50)
        val restored=Identity(restored=app.submarine.net.TransferSigner(p.signer))
        require(p.contacts.all { it.id.matches(Regex("[a-f0-9]{64}")) && it.id!=restored.id && it.port in 1..65535 && (it.diskUrl.isEmpty() || app.submarine.net.validPublicDiskUrl(it.diskUrl)) })
        require(p.contacts.distinctBy {it.id}.size==p.contacts.size)
        require(p.diskPath.isEmpty() || validId(p.diskPath.removePrefix("app:/submarine-")) && p.diskPath.startsWith("app:/submarine-"))
        require(p.diskUrl.isEmpty() || p.diskPath.isNotEmpty() && app.submarine.net.validPublicDiskUrl(p.diskUrl))
        require(p.cloud.size in 1..8192)
        com.google.crypto.tink.hybrid.HybridConfig.register()
        val handle=com.google.crypto.tink.CleartextKeysetHandle.read(com.google.crypto.tink.BinaryKeysetReader.withBytes(p.cloud))
        val probe="Submarine".toByteArray()
        val ciphertext=handle.publicKeysetHandle.getPrimitive(com.google.crypto.tink.HybridEncrypt::class.java).encrypt(probe,probe)
        require(handle.getPrimitive(com.google.crypto.tink.HybridDecrypt::class.java).decrypt(ciphertext,probe).contentEquals(probe))
    }
    @Synchronized private fun installProfile(p:TransferProfile) {
        val restored=Identity(restored=app.submarine.net.TransferSigner(p.signer))
        val next=VaultState(name=p.name,status=p.status,avatar=p.avatar,peers=p.contacts,diskPath=p.diskPath,diskUrl=p.diskUrl)
        files.write("profile-signer",codec.encodeToString(p.signer).toByteArray())
        files.write("cloud-key-v1",p.cloud)
        files.write("history",codec.encodeToString(next).toByteArray())
        files.delete("profile-install")
        identity=restored
        crypto=null
        mutable.value=next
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
                android.graphics.fonts.Font.Builder(file).build()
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
    suspend fun detailedSubmarine(enabled: Boolean) = change { it.copy(detailedSubmarine = enabled) }
    suspend fun settings(dark: Boolean, read: Boolean, typing: Boolean) = change { it.copy(dark = dark, sendReadReceipts = read, sendTyping = typing) }
    suspend fun removePeer(id: String, history: Boolean) = change { s ->
        val ids = s.events.filter { it.chatId == id }.map { it.id }.toSet()
        s.copy(chatPins=if(history) s.chatPins-id else s.chatPins,peers = s.peers.filterNot { it.id == id },contactVkInvites=s.contactVkInvites-id,nickTints=s.nickTints-id,statusActivity=s.statusActivity-id,outbox = s.outbox.filterNot { it in ids },
            events = if(history) s.events.filterNot { it.chatId == id } else s.events,
            delivered = if(history) s.delivered-ids else s.delivered,
            seen = if(history) s.seen-ids else s.seen,
            hiddenMessages = if(history) s.hiddenMessages-ids else s.hiddenMessages,
            callHistory = if(history) s.callHistory.filterNot { it.peer == id } else s.callHistory)
    }
    suspend fun palette(value: String) { require(value in setOf("ocean","blue","violet","amber","rose","graphite")); change { it.copy(themePalette = value) } }
    suspend fun visualEffect(value: String) { require(value in setOf("off","blur","glass")); change { it.copy(visualEffect = value) } }
    private suspend fun encodeWallpaper(uri:Uri):ByteArray = withContext(Dispatchers.IO) {
            val bitmap = android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(context.contentResolver,uri)) { decoder,info,_ ->
                val scale = minOf(1f,1280f/maxOf(info.size.width,info.size.height))
                decoder.setTargetSize(maxOf(1,(info.size.width*scale).toInt()),maxOf(1,(info.size.height*scale).toInt()))
                decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
            }
            try { val out = java.io.ByteArrayOutputStream(); bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG,82,out)
                out.toByteArray()
            } finally { bitmap.recycle() }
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
        val old = if(list) state.value.listWallpaper else state.value.chatWallpaper
        change { if(list) it.copy(listWallpaper = key) else it.copy(chatWallpaper = key) }
        if(old.isNotEmpty()) withContext(Dispatchers.IO) { files.delete(old) }
    }
    suspend fun wallpaperBytes(key: String): ByteArray = withContext(Dispatchers.IO) { require(key.startsWith("wallpaper-")); files.read(key) }
    fun addresses(): List<String> = runCatching { NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }.flatMap { it.inetAddresses.toList() }.filter { !it.isLoopbackAddress && !it.isLinkLocalAddress && it.hostAddress?.contains(':') == false }.mapNotNull { it.hostAddress }.distinct() }.getOrDefault(emptyList())
    fun invitation(): String {
        val value = if(state.value.diskUrl.isNotEmpty()) cloudCrypto.invitation(state.value.name,state.value.diskUrl) else Invitation(fingerprint = identity.id, name = state.value.name, hosts = addresses())
        return "submarine://invite/" + Base64.encodeToString(codec.encodeToString(value).toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }
    fun parseInvitation(input: String): Invitation {
        require(input.startsWith("submarine://invite/") && input.length < 10_000) { "Нужна ссылка-приглашение Submarine" }
        val value = codec.decodeFromString<Invitation>(Base64.decode(input.removePrefix("submarine://invite/"), Base64.URL_SAFE).toString(Charsets.UTF_8))
        require(value.version in 1..2 && value.fingerprint.matches(Regex("[a-f0-9]{64}")) && value.fingerprint != identity.id && value.name.length in 1..32 && value.port in 1..65535 && value.hosts.size <= 16) { "Приглашение некорректно или принадлежит вам" }
        if(value.version == 2) require(app.submarine.net.verifyCloudInvitation(value)) { "Подпись приглашения Диска не подтверждена" }
        return value
    }
    suspend fun configureDisk(path: String,url: String) = change { it.copy(diskPath = path,diskUrl = url) }
    suspend fun addPeer(invite: Invitation, host: String) {
        if(invite.version == 2) require(app.submarine.net.verifyCloudInvitation(invite))
        else require(host.isNotBlank() && host.length <= 253 && host.none { it.isWhitespace() || it in "/\\?#@" }) { "Введите IP-адрес или имя узла без протокола" }
        change { state ->
            val existing=state.peers.find { it.id==invite.fingerprint }
            require(state.peers.size<50 || existing!=null)
            val peer=(existing ?: Peer(invite.fingerprint,invite.name,host)).copy(name=invite.name,host=host,port=invite.port,diskUrl=invite.diskUrl,signingKey=invite.signingKey,encryptionKey=invite.encryptionKey)
            state.copy(peers=if(existing==null) state.peers+peer else state.peers.map { if(it.id==peer.id) peer else it })
        }
    }
    suspend fun updateHost(peer: Peer, host: String) = addPeer(Invitation(fingerprint = peer.id, name = peer.name, hosts = listOf(host), port = peer.port), host)
    private fun append(s: VaultState, e: Event): VaultState {
        validateEvent(e)
        s.events.find { it.id == e.id }?.let { existing -> require(existing == e) { "Конфликт идентификаторов" }; return s }
        require(s.events.size < 20_000) { "Достигнут лимит истории (20 000 событий)" }
        return s.copy(events = s.events + e, outbox = if (e.chatId != identity.id && e.origin == identity.id) s.outbox + e.id else s.outbox)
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
    suspend fun send(chat: String, text: String, quote: String = "", forwarded: Boolean = false, attachment: Attachment? = null, replyTo: ReplyReference? = null) {
        require(text.isNotBlank() || attachment != null)
        val outgoing=attachment ?: if(!forwarded) linkAttachment(text) else null
        change { s -> require(chat == identity.id || s.peers.any { it.id == chat }); append(s, Event(chatId = chat, origin = identity.id, timestamp = maxOf(System.currentTimeMillis(),(s.events.filter { it.origin == identity.id }.maxOfOrNull { it.timestamp } ?: 0)+1), text = text.trim(), quote = quote.take(500), forwarded = forwarded, attachment = outgoing, replyTo = replyTo)) }
    }
    suspend fun edit(message: Message, text: String, file: Attachment? = null) = mutate(message, Kind.EDIT, text.trim(), file?.takeIf { it!=message.base.attachment })
    suspend fun sendAlbum(chat: String, text: String, quote: String, attachments: List<Attachment>, replyTo: ReplyReference? = null) {
        require(attachments.size in 1..10)
        val album = if(attachments.size > 1) newId() else ""
        change { initial ->
            require(chat == identity.id || initial.peers.any { it.id == chat })
            val timestamp = maxOf(System.currentTimeMillis(),(initial.events.filter { it.origin == identity.id }.maxOfOrNull { it.timestamp } ?: 0)+1)
            attachments.foldIndexed(initial) { index,s,file -> append(s,Event(chatId = chat,origin = identity.id,timestamp = timestamp+index,
                text = if(index == 0) text.trim() else "",quote = if(index == 0) quote.take(500) else "",attachment = file,albumId = album,replyTo = if(index == 0) replyTo else null)) }
        }
    }
    suspend fun delete(message: Message) = mutate(message, Kind.DELETE, "")
    suspend fun recordCall(log: CallLog) = change { s -> s.copy(callHistory = (s.callHistory.filterNot { it.id == log.id }+log)) }
    suspend fun clearHistory(chat: String) = change { s ->
        s.copy(hiddenMessages = s.hiddenMessages + s.events.filter { it.chatId == chat && it.kind == Kind.MESSAGE }.map { it.id },callHistory = s.callHistory.filterNot { it.peer == chat })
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
                }
            }
        }
    }
    private suspend fun mutate(message: Message, kind: Kind, text: String, replacement:Attachment?=null) {
        require(message.base.origin == identity.id && !message.deleted)
        if(kind == Kind.EDIT) require(text.isNotBlank() || replacement!=null || message.base.attachment!=null)
        change { s -> val revision = (s.events.filter { it.chatId == message.base.chatId && it.messageId == message.base.messageId && it.origin == identity.id }.maxOfOrNull { it.revision } ?: 0) + 1
            append(s, Event(chatId = message.base.chatId, origin = identity.id, messageId = message.base.messageId, kind = kind, revision = revision, text = text,attachment=replacement)) }
    }
    suspend fun reportRead(chat: String) = change { s ->
        require(s.peers.any { it.id == chat })
        val incoming = s.events.filter { it.chatId == chat && it.origin == chat && it.kind == Kind.MESSAGE }
        incoming.fold(s.copy(seen = s.seen + incoming.map { it.id })) { next,event ->
            if(next.events.any { it.chatId == chat && it.origin == identity.id && it.kind == Kind.READ && it.messageId == event.messageId && it.targetAuthor == chat }) next
            else append(next,Event(chatId = chat,origin = identity.id,messageId = event.messageId,kind = Kind.READ,targetAuthor = chat))
        }
    }
    suspend fun read(chat: String, ids: Set<String>? = null) {
        if(chat == identity.id) return
        val unread = unreadMessages(state.value,chat,identity.id).map { it.base }.filter { ids == null || it.id in ids }
        if(unread.isEmpty()) return
        change { s -> unread.fold(s.copy(seen = s.seen + unread.map { it.id })) { next, event -> if(!s.sendReadReceipts || next.events.any { it.chatId == chat && it.origin == identity.id && it.kind == Kind.READ && it.messageId == event.messageId }) next else append(next, Event(chatId = chat, origin = identity.id, messageId = event.messageId, kind = Kind.READ, targetAuthor = chat)) } }
    }
    suspend fun acknowledge(event: Event) = change { it.copy(outbox = it.outbox - event.id, delivered = it.delivered + event.id) }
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
        state.copy(acceptVkInvites=enabled,contactVkInvites=if(enabled) state.contactVkInvites else emptyMap())
    }
    suspend fun receive(peer: String, packet: Packet): String? = receiveMutex.withLock {
        require(state.value.peers.any { it.id == peer }) { "Контакт удалён" }
        require(packet.version == 1 && packet.name.length in 1..32 && packet.status.length <= 80)
        val incoming = packet.event?.copy(chatId = peer, origin = peer)
        incoming?.let { validateEvent(it); if(it.kind == Kind.READ) require(it.targetAuthor == identity.id) }
        if(incoming != null && state.value.events.any { it.id == incoming.id && it.origin != peer }) error("Конфликт идентификаторов")
        incoming?.attachment?.let { attachment ->
            if(state.value.events.none { it.id == incoming.id }) {
                require(state.value.events.none { it.origin == peer && it.attachment?.id == attachment.id && it.attachment.sha256 != attachment.sha256 }) { "Конфликт вложений" }
                val encoded = packet.data ?: error("Нет данных вложения")
                require(encoded.length <= MAX_ATTACHMENT * 4 / 3 + 8)
                val bytes = Base64.decode(encoded, Base64.NO_WRAP)
                require(bytes.size == attachment.size && digest(bytes) == attachment.sha256) { "Вложение повреждено" }
                withContext(Dispatchers.IO) { files.write("file-${peer}-${attachment.id}", bytes) }
                if(attachment.mime=="audio/x-submarine-voice") VoiceWaveform.embedded(bytes)?.let {attachmentCache.storeWaveform(attachment.sha256,it.pack())}
            }
        }
        require((packet.avatar?.length ?: 0) <= 65_536) { "Аватар слишком большой" }
        // Profile-only packets have no attachment. Their optional data carries the edit time
        // without adding a wire field that older clients would reject.
        val profileData=packet.data.takeIf { incoming==null && packet.call==null }
        val tint=parseNickTint(profileData)
        val statusTime=(if(tint==null) profileData else profileData?.substringAfterLast('/'))?.toLongOrNull()?.coerceIn(0,System.currentTimeMillis()) ?: 0L
        fun acceptsStatus(state:VaultState)=statusTime >= (state.statusActivity[peer] ?: 0L)
        val snapshot=state.value
        val profileChanged = snapshot.peers.any { it.id == peer && (it.name != packet.name || (acceptsStatus(snapshot) && it.status != packet.status) || (packet.avatar != null && it.avatar != packet.avatar)) }
        if(incoming != null || profileChanged || statusTime>(snapshot.statusActivity[peer] ?: 0L) || (tint?.revision ?: 0)>(snapshot.nickTints[peer]?.revision ?: 0)) change { state ->
            require(state.peers.any { it.id==peer })
            val activity=if(statusTime>(state.statusActivity[peer] ?: 0L)) state.statusActivity+(peer to statusTime) else state.statusActivity
            val tints=if(tint!=null && tint.revision>(state.nickTints[peer]?.revision ?: 0)) state.nickTints+(peer to tint) else state.nickTints
            val updated=state.copy(nickTints=tints,statusActivity=activity,peers=state.peers.map { if(it.id==peer) it.copy(name=packet.name,status=if(acceptsStatus(state)) packet.status else it.status,avatar=packet.avatar ?: it.avatar) else it })
            if(incoming==null) return@change updated
            val received=append(updated,incoming)
            if(incoming.kind!=Kind.GROUP || received===updated) return@change received
            val wire=codec.decodeFromString<GroupWire>(incoming.text)
            val group=state.groups.find { it.id==wire.group }
            val file=incoming.attachment
            val localEvent=if(file!=null && wire.op=="say" && group?.admin==identity.id && !group.closed && peer in group.members) {
                val copy=file.copy(id=newId())
                files.write("file-${identity.id}-${copy.id}",files.read("file-$peer-${file.id}"))
                incoming.copy(attachment=copy)
            } else incoming
            receiveGroup(received,peer,localEvent)
        }
        incoming?.id
    }
    suspend fun peerProfile(peer: String, name: String, status: String, avatar: String = "") {
        require(name.length in 1..32 && status.length <= 80 && avatar.length <= 65_536)
        val current = state.value.peers.find { it.id == peer } ?: return
        if(current.name != name || current.status != status || current.avatar != avatar) change { it.copy(peers = it.peers.map { p -> if(p.id == peer) p.copy(name = name, status = status, avatar = avatar) else p }) }
    }
    suspend fun importFile(uri: Uri): Attachment = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        var name = "Вложение"
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if(cursor.moveToFirst()) { name = cursor.getString(0).orEmpty().take(180).ifBlank { "Вложение" }; if(!cursor.isNull(1)) require(cursor.getLong(1) <= MAX_ATTACHMENT) { "Лимит вложения: 10 МБ" } }
        }
        val bytes = resolver.openInputStream(uri)?.use { input -> val output = java.io.ByteArrayOutputStream(); val buffer = ByteArray(16_384); while(true) { val n = input.read(buffer); if(n < 0) break; require(output.size() + n <= MAX_ATTACHMENT) { "Лимит вложения: 10 МБ" }; output.write(buffer,0,n) }; output.toByteArray() } ?: error("Файл недоступен")
        require(bytes.isNotEmpty()) { "Пустой файл" }
        val item = Attachment(newId(), name, resolver.getType(uri)?.take(100) ?: "application/octet-stream", bytes.size, digest(bytes))
        files.write("file-${identity.id}-${item.id}", bytes); item
    }
    suspend fun attachmentBytes(author: String, attachment: Attachment): ByteArray = withContext(Dispatchers.IO) {
        val bytes = files.read("file-${author}-${attachment.id}")
        require(bytes.size == attachment.size && digest(bytes) == attachment.sha256); bytes
    }
    suspend fun cancelOutgoing(id:String) = change { s ->
        val event=s.events.find { it.id==id && it.origin==identity.id && it.kind==Kind.MESSAGE && it.id in s.outbox } ?: return@change s
        val ids=s.events.filter { it.origin==identity.id && it.chatId==event.chatId && it.messageId==event.messageId && it.id in s.outbox }.map { it.id }.toSet()
        s.copy(events=s.events.filterNot { it.id in ids },outbox=s.outbox.filterNot { it in ids })
    }
    suspend fun forward(message:Message,chat:String)=forward(listOf(message),chat)
    suspend fun forward(selected:List<Message>,chat:String) = change { initial ->
        require(selected.size in 1..20) { "Можно переслать до 20 сообщений" }
        val destination=initial.groups.find { it.id==chat && !it.closed && identity.id in it.members }
        require(destination!=null || chat==identity.id || initial.peers.any { it.id==chat })
        val source=selected.first().base.chatId
        require(selected.all { it.base.chatId==source })
        val ids=selected.mapTo(hashSetOf()) {it.base.id}
        val sourceGroup=initial.groups.find { it.id==source && !it.closed && identity.id in it.members }
        val ordered=sourceGroup?.lines?.filter { it.id in ids }?.map { it.asMessage(sourceGroup) }
            ?: messages(initial,source,identity.id).filter {it.base.id in ids}
        require(ordered.size==selected.size && ordered.none {it.deleted}) {"Выбранное сообщение уже удалено"}
        val timestamp=maxOf(System.currentTimeMillis(),1+(initial.events.filter {it.origin==identity.id}.maxOfOrNull {it.timestamp} ?: 0))
        val albums=mutableMapOf<Pair<String,String>,String>()
        val createdFiles=mutableListOf<String>()
        try {
            ordered.foldIndexed(initial) { index,state,message ->
                val file=message.base.attachment?.let { original ->
                    val bytes=files.read("file-${message.base.origin}-${original.id}")
                    require(bytes.size==original.size && digest(bytes)==original.sha256) {"Вложение повреждено"}
                    original.copy(id=newId()).also { copy ->
                        val key="file-${identity.id}-${copy.id}"
                        createdFiles.add(key)
                        files.write(key,bytes)
                    }
                }
                val album=message.base.albumId.takeIf {it.isNotEmpty()}?.let {albums.getOrPut(message.base.origin to it){newId()}}.orEmpty()
                if(destination==null) append(state,Event(chatId=chat,origin=identity.id,timestamp=timestamp+index,text=message.text,forwarded=true,attachment=file,albumId=album))
                else {
                    require(message.text.length<=3000) {"Текст превышает лимит группы в 3000 символов"}
                    val wire=GroupWire("say",chat,message.text,author="forwarded")
                    if(destination.admin==identity.id) adminAction(state,state.groups.first { it.id==chat },identity.id,wire,file)
                    else groupSend(state,destination.admin,wire,file)
                }
            }
        } catch(e:Exception) {
            createdFiles.forEach {files.delete(it)}
            throw e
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
