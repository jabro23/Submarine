package app.submarine.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal data class PendingIncoming(val chat:String,val id:String,val author:String,val failed:Boolean=false,val confirmed:Boolean=false,
    val attachment:Boolean=false,val visible:Boolean=true,val text:String="")

/** Volatile load hints for authenticated incoming messages. The vault stays authoritative. */
internal class PendingIncomingMessages(private val scope:CoroutineScope) {
    private val pending=MutableStateFlow<List<PendingIncoming>>(emptyList())
    val items=pending.asStateFlow()
    private val finished=MutableStateFlow<List<PendingIncoming>>(emptyList())
    val completedAttachments=finished.asStateFlow()
    private val anonymous=MutableStateFlow<Map<String,Int>>(emptyMap())
    val anonymousTransfers=anonymous.asStateFlow()
    private val timers=mutableMapOf<Pair<String,String>,Job>()

    @Synchronized fun expect(state:VaultState,self:String,chat:String,id:String,author:String):Boolean =
        expect(state,self,chat,id,author,false,true,"")

    @Synchronized fun expect(state:VaultState,self:String,chat:String,id:String,author:String,attachment:Boolean,immediate:Boolean,text:String):Boolean {
        val group=state.groups.find { it.id==chat && !it.closed && !it.invited && self in it.members }
        val allowed=if(group==null) author==chat && state.peers.any { it.id==chat } else author in group.members && author!=self
        if(!allowed || !validId(id)) return false
        val existing=pending.value.find { it.chat==chat && it.id==id }
        if(existing!=null) {
            if(attachment && !existing.confirmed) pending.value=pending.value.map {
                if(it==existing) it.copy(attachment=true,visible=it.visible || immediate,text=text.ifBlank { it.text }) else it
            }
            return false
        }
        if(
            pending.value.size>=24 || pending.value.count { it.chat==chat }>=6) return false
        val hint=PendingIncoming(chat,id,author,attachment=attachment,visible=immediate,text=text.take(3000))
        if(delivered(state,hint)) return false
        pending.value=pending.value+hint
        schedule(hint)
        return true
    }

    @Synchronized fun anonymousTransfer(chat:String,starting:Boolean) {
        val count=(anonymous.value[chat] ?: 0)+(if(starting) 1 else -1)
        anonymous.value=if(count>0) anonymous.value+(chat to count) else anonymous.value-chat
    }

    @Synchronized fun seenAttachments(chat:String,ids:Set<String>) {
        if(ids.isNotEmpty()) finished.value=finished.value.filterNot { it.chat==chat && it.id in ids }
    }
    @Synchronized fun dismiss(chat:String,id:String) {
        timers.remove(chat to id)?.cancel()
        pending.value=pending.value.filterNot { it.chat==chat && it.id==id }
    }

    @Synchronized fun retry(chat:String,id:String):Boolean {
        val hint=pending.value.find { it.chat==chat && it.id==id && it.failed && !it.confirmed } ?: return false
        pending.value=pending.value.map { if(it==hint) it.copy(failed=false) else it }
        schedule(hint)
        return true
    }

    @Synchronized fun received(state:VaultState) {
        val confirmed=pending.value.filter { !it.confirmed && delivered(state,it) }
        if(confirmed.isEmpty()) return
        pending.value=pending.value.map { if(it in confirmed) it.copy(confirmed=true,failed=false) else it }
        val delayed=confirmed.filter { it.attachment && it.visible }
        if(delayed.isNotEmpty()) finished.value=(finished.value+delayed).distinctBy { it.chat to it.id }.takeLast(96)
        confirmed.forEach { hint ->
            val key=hint.chat to hint.id
            timers.remove(key)?.cancel()
            timers[key]=scope.launch {
                delay(3_000)
                synchronized(this@PendingIncomingMessages) {
                    pending.value=pending.value.filterNot { it.chat==hint.chat && it.id==hint.id && it.confirmed }
                    timers.remove(key)
                }
            }
        }
    }

    private fun delivered(state:VaultState,hint:PendingIncoming):Boolean =
        state.events.any { it.chatId==hint.chat && it.id==hint.id && it.origin==hint.author && it.kind==Kind.MESSAGE } ||
            state.groups.any { group -> group.id==hint.chat && group.lines.any { it.id==hint.id && it.author==hint.author } }

    private fun schedule(hint:PendingIncoming) {
        val key=hint.chat to hint.id
        timers.remove(key)?.cancel()
        timers[key]=scope.launch {
            delay(700)
            synchronized(this@PendingIncomingMessages) {
                pending.value=pending.value.map { if(it.chat==hint.chat && it.id==hint.id && !it.confirmed) it.copy(visible=true) else it }
            }
            delay(if(hint.attachment) 14_300 else 89_300)
            synchronized(this@PendingIncomingMessages) {
                pending.value=pending.value.map { if(it.chat==hint.chat && it.id==hint.id) it.copy(failed=true) else it }
            }
            delay(if(hint.attachment) 105_000 else 30_000)
            synchronized(this@PendingIncomingMessages) {
                pending.value=pending.value.filterNot { it.chat==hint.chat && it.id==hint.id }
                timers.remove(key)
            }
        }
    }
}
