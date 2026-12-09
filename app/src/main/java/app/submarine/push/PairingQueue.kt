package app.submarine.push

import kotlinx.serialization.Serializable

internal const val MAX_PAIRING_WAITING=8
internal const val MAX_PAIRING_ATTEMPTS=8
internal const val PAIRING_TTL=300_000L
internal const val PAIRING_CLOCK_MARGIN=5_000L

@Serializable internal data class PendingPair(
    val profile:String,val peer:String,val request:String,val key:String="",
    val approved:Boolean=false,val submitted:Boolean=false,val sent:Boolean=false,val reply:String="",
    val nonce:String="",val expires:Long=0,val attempts:Int=0,val nextAttempt:Long=0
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
    fun enqueue(item:PendingPair):PairRecord {
        if(item.nonce in reviewed || operator?.peer==item.peer || waiting.any { it.peer==item.peer || it.nonce==item.nonce } ||
            waiting.size>=MAX_PAIRING_WAITING) return this
        return copy(waiting=waiting+item)
    }

    fun decide(nonce:String,approve:Boolean,now:Long):PairRecord {
        val head=waiting.firstOrNull() ?: return this
        if(operator!=null || head.nonce!=nonce || head.expires<=now) return this
        val recent=(reviewed+(head.nonce to head.expires)).entries.sortedByDescending { it.value }.take(64)
            .associate { it.key to it.value }
        return copy(operator=head.copy(approved=approve,reply=if(approve) "" else "declined"),
            waiting=waiting.drop(1),reviewed=recent)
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
