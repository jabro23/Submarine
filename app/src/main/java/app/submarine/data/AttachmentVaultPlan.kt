package app.submarine.data

import app.submarine.core.*

internal data class VaultAttachment(val author:String,val file:Attachment) {
    val key get() = "file-$author-${file.id}"
}

internal data class AttachmentVaultPlan(
    val known:Map<String,VaultAttachment>,val referencedHashes:Set<String>,val protectedKeys:Set<String>
) {
    val eligible get()=known.values.filter { it.file.sha256 in referencedHashes && it.key !in protectedKeys }
    val unused get()=known.values.filter { it.file.sha256 !in referencedHashes && it.key !in protectedKeys }
}

internal fun attachmentVaultPlan(state:VaultState,self:String):AttachmentVaultPlan {
    val known=linkedMapOf<String,VaultAttachment>()
    val referenced=hashSetOf<String>()
    val protected=hashSetOf<String>()
    val queued=state.outbox.toHashSet()
    fun record(author:String,file:Attachment?,live:Boolean=false,keep:Boolean=false) {
        if(file==null || author.isBlank()) return
        val ref=VaultAttachment(author,file)
        known[ref.key]=ref
        if(live || keep) referenced.add(file.sha256)
        if(keep) protected.add(ref.key)
    }

    for(event in state.events) {
        val pending=event.id in queued || (event.origin==self && event.chatId!=self && event.id !in state.delivered)
        record(event.origin,event.attachment,keep=pending)
    }
    for((chat,events) in state.events.asSequence().filter { it.kind!=Kind.GROUP }.groupBy { it.chatId }) {
        for(message in messages(state,chat,self,events)) if(!message.deleted)
            record(message.base.origin,message.base.attachment,live=true,
                keep=chat==self || message.base.id in state.chatFavorites[chat].orEmpty() ||
                    state.chatPins[chat]?.get(message.base.id)?.active==true ||
                    (message.base.origin!=self && message.base.id !in state.seen))
    }
    for(group in state.groups) {
        record(group.admin,group.avatar,keep=true)
        record(group.admin,group.wallpaper,keep=true)
        for(line in group.lines) {
            val pending=line.id in group.pendingLineIds || group.pins[line.id]?.active==true ||
                line.id in state.groupUnread[group.id].orEmpty() || line.id in state.chatFavorites[group.id].orEmpty()
            record(line.attachmentOwner(group),line.attachment,live=line.id !in group.hiddenLines,keep=pending)
            if(pending) {
                record(line.author,line.attachment,keep=true)
                record(group.admin,line.attachment,keep=true)
            }
        }
    }
    return AttachmentVaultPlan(known,referenced,protected)
}

internal val attachmentOriginalLimitOptions=listOf(0,128,256,512,1024,2048,4096,8192)
internal const val ATTACHMENT_ORPHAN_GRACE_MS=7*24*60*60*1000L

/** Only independently stored, old, read personal messages qualify in a write emergency. */
internal fun emergencyAttachmentCandidates(state:VaultState,self:String,now:Long):List<Event> {
    val plan=attachmentVaultPlan(state,self)
    val protectedHashes=plan.protectedKeys.mapNotNullTo(hashSetOf()) { plan.known[it]?.file?.sha256 }
    val groupHashes=state.groups.flatMap { it.lines }.mapNotNullTo(hashSetOf()) { it.attachment?.sha256 }
    val eventCounts=state.events.mapNotNull { it.attachment?.sha256 }.groupingBy { it }.eachCount()
    return state.peers.flatMap { peer ->
        messages(state,peer.id,self).filter { msg ->
            val event=msg.base
            val file=event.attachment ?: return@filter false
            !msg.deleted && !msg.edited && event.kind==Kind.MESSAGE &&
                event.timestamp in 1..(now-ATTACHMENT_ORPHAN_GRACE_MS) &&
                event.id !in state.outbox && file.sha256 !in protectedHashes &&
                file.sha256 !in groupHashes && eventCounts[file.sha256]==1 &&
                (if(event.origin==self) msg.delivered && msg.read else event.id in state.seen)
        }.map { it.base }
    }
}

internal data class AttachmentCleanupResult(val savedBytes:Long,val archived:Int,val retained:Int,val interrupted:Boolean,val moreWork:Boolean=false)
internal data class AttachmentCleanupProgress(val processed:Int,val total:Int,val savedBytes:Long)
