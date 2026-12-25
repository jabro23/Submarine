package app.submarine.push

import kotlinx.serialization.Serializable

internal const val MAX_PAIRING_WAITING=8
internal const val MAX_PAIRING_ATTEMPTS=8
internal const val PAIRING_TTL=7*24*60*60_000L
internal const val PAIRING_CLOCK_MARGIN=5_000L

@Serializable internal data class PendingPair(
    val profile:String,val peer:String,val request:String,val key:String="",
    val approved:Boolean=false,val submitted:Boolean=false,val sent:Boolean=false,val reply:String="",
    val nonce:String="",val expires:Long=0,val attempts:Int=0,val nextAttempt:Long=0,
    val relayQueued:Boolean=false,val decision:String="",val decisionSent:Boolean=false,
    val sentAt:Long=0,val renewals:Int=0
) {
    fun fresh(profile:String,now:Long)=this.profile==profile && expires-now in 1L..(PAIRING_TTL+PAIRING_CLOCK_MARGIN)
    fun ready(now:Long)=now<expires && attempts<MAX_PAIRING_ATTEMPTS && now>=nextAttempt
    fun attempted(now:Long)=copy(attempts=attempts+1,nextAttempt=now+minOf(40_000L,5_000L shl attempts.coerceIn(0,3)))
    fun nextStage()=copy(attempts=0,nextAttempt=0)
}

@Serializable internal data class PairRecord(
    val requester:PendingPair?=null,val operator:PendingPair?=null,
    val reviewed:Map<String,Long> = emptyMap(),val waiting:List<PendingPair> = emptyList()
) {
    fun needingReview(reviewIds:Set<String>?, pending:Int):PendingPair? {
        val submitted=(listOfNotNull(operator)+waiting).filter {
            it.relayQueued && it.submitted && it.reply.isEmpty() && it.decision.isEmpty()
        }
        if(reviewIds!=null) return submitted.firstOrNull { it.nonce in reviewIds }
        // Older relays report only a count. Never guess which of several contacts needs approval.
        return if(pending==1) submitted.singleOrNull() else null
    }

    fun enqueue(item:PendingPair):PairRecord {
        if(item.nonce in reviewed || operator?.nonce==item.nonce || waiting.any { it.nonce==item.nonce }) return this
        val former=listOfNotNull(operator?.takeIf { it.peer==item.peer },waiting.firstOrNull { it.peer==item.peer })
        if(former.any { it.expires>=item.expires }) return this
        if(former.isEmpty() && waiting.size+(if(operator==null) 0 else 1)>=MAX_PAIRING_WAITING) return this
        val recent=(reviewed+former.associate { it.nonce to it.expires }).entries.sortedByDescending { it.value }
            .take(64).associate { it.key to it.value }
        return copy(operator=operator?.takeUnless { it.peer==item.peer },waiting=waiting.filterNot { it.peer==item.peer }+item,reviewed=recent)
    }

    fun decide(nonce:String,approve:Boolean,now:Long):PairRecord {
        operator?.takeIf { it.relayQueued && it.nonce==nonce && it.expires>now && it.reply.isEmpty() && it.decision.isEmpty() }?.let {
            return copy(operator=it.copy(decision=if(approve) "approve" else "reject").nextStage())
        }
        val forwarded=waiting.firstOrNull { it.relayQueued && it.nonce==nonce && it.expires>now && it.decision.isEmpty() }
        if(forwarded!=null) {
            return copy(waiting=waiting.map {
                if(it==forwarded) it.copy(decision=if(approve) "approve" else "reject").nextStage() else it
            })
        }
        val head=waiting.firstOrNull() ?: return this
        if(operator!=null || head.nonce!=nonce || head.expires<=now) return this
        val recent=(reviewed+(head.nonce to head.expires)).entries.sortedByDescending { it.value }.take(64)
            .associate { it.key to it.value }
        return copy(operator=head.copy(approved=approve,reply=if(approve) "" else "declined"),
            waiting=waiting.drop(1),reviewed=recent)
    }

    fun moveToRelay(now:Long):PairRecord {
        if(operator!=null) return this
        val head=waiting.firstOrNull { it.ready(now) && !it.submitted }
            ?: waiting.firstOrNull { it.ready(now) } ?: return this
        val recent=(reviewed+(head.nonce to head.expires)).entries.sortedByDescending { it.value }.take(64)
            .associate { it.key to it.value }
        return copy(operator=head.copy(approved=true,relayQueued=true),waiting=waiting-head,reviewed=recent)
    }

    fun deferOperator(now:Long):PairRecord {
        val active=operator?.takeIf { it.relayQueued && it.submitted && it.reply.isEmpty() } ?: return this
        return copy(operator=null,waiting=waiting+active.copy(attempts=0,nextAttempt=now+30_000L))
    }

    fun takeReply(nonce:String,payload:String,now:Long):PairRecord {
        val active=operator ?: return this
        if(active.nonce==nonce) return copy(operator=active.copy(reply=payload).nextStage())
        val queued=waiting.firstOrNull { it.nonce==nonce && it.relayQueued && it.submitted && it.expires>now } ?: return this
        return copy(operator=queued.copy(reply=payload).nextStage(),waiting=waiting-queued+active.nextStage())
    }

    fun prune(profile:String,operatorProfile:String,signedIn:Boolean,enabled:Boolean,now:Long):PairRecord {
        if(!signedIn) return PairRecord()
        val operating=profile==operatorProfile
        return copy(
            requester=requester?.takeIf { !enabled && it.fresh(profile,now) },
            operator=operator?.takeIf { operating && it.fresh(profile,now) },
            reviewed=reviewed.filterValues { it>now }.takeIf { operating }.orEmpty(),
            waiting=waiting.filter { operating && it.fresh(profile,now) }.take(MAX_PAIRING_WAITING)
        )
    }
}
