package app.submarine.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal data class PendingIncoming(val chat:String,val id:String,val author:String,val failed:Boolean=false,val confirmed:Boolean=false)

/** Volatile load hints from a future authenticated push transport. The vault stays authoritative. */
internal class PendingIncomingMessages(private val scope:CoroutineScope) {
    private val pending=MutableStateFlow<List<PendingIncoming>>(emptyList())
    val items=pending.asStateFlow()
    private val timers=mutableMapOf<Pair<String,String>,Job>()

    @Synchronized fun expect(state:VaultState,self:String,chat:String,id:String,author:String):Boolean {
        val group=state.groups.find { it.id==chat && !it.closed && !it.invited && self in it.members }
        val allowed=if(group==null) author==chat && state.peers.any { it.id==chat } else author in group.members && author!=self
        if(!allowed || !validId(id) || pending.value.any { it.chat==chat && it.id==id } ||
            pending.value.size>=24 || pending.value.count { it.chat==chat }>=6) return false
        val hint=PendingIncoming(chat,id,author)
        if(delivered(state,hint)) return false
        pending.value=pending.value+hint
        schedule(hint)
        return true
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
            delay(15_000)
            synchronized(this@PendingIncomingMessages) {
                pending.value=pending.value.map { if(it.chat==hint.chat && it.id==hint.id) it.copy(failed=true) else it }
            }
            delay(105_000)
            synchronized(this@PendingIncomingMessages) {
                pending.value=pending.value.filterNot { it.chat==hint.chat && it.id==hint.id }
                timers.remove(key)
            }
        }
    }
}
