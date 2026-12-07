package app.submarine.core

import kotlinx.serialization.Serializable

const val CALL_RING_TIMEOUT_MS = 120_000L
const val CALL_SIGNAL_TTL_MS = 180_000L
private const val MISSED_CALL_RECOVERY_MS = 24*60*60*1_000L
internal const val MISSED_CALL = "Пропущенный входящий вызов"
internal const val MISSED_WHILE_BUSY = "Пропущен: другой звонок"

@Serializable enum class CallSignalKind { OFFER, ANSWER, ICE, END, BUSY }
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable data class CallSignal(val id: String = newId(),val callId: String,val kind: CallSignalKind,val body: String = "",val mid: String = "",val line: Int = 0,val createdAt: Long = System.currentTimeMillis(),@kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val turn: TurnConfiguration? = null,@kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val conference:Boolean=false,@kotlinx.serialization.Transient val sharedInvite:SharedVkInvite?=null)
fun validCallSignal(signal: CallSignal,now: Long = System.currentTimeMillis()): Boolean =
    validId(signal.id) && validId(signal.callId) && signal.createdAt in (now-CALL_SIGNAL_TTL_MS)..(now+15_000) &&
        signal.body.length <= 65_536 && signal.mid.length <= 64 && signal.line in 0..64 &&
        (signal.sharedInvite?.let { signal.kind==CallSignalKind.OFFER && it.revision>0 && (it.link.isEmpty() || validVkCallLink(it.link)) } ?: true) &&
        (!signal.conference || signal.kind==CallSignalKind.OFFER) && (signal.turn == null || signal.kind == CallSignalKind.OFFER && validTurnConfiguration(signal.turn,now))

internal fun recoverableMissedOffer(signal:CallSignal,now:Long=System.currentTimeMillis()):Boolean =
    signal.kind==CallSignalKind.OFFER && signal.createdAt in (now-MISSED_CALL_RECOVERY_MS)..(now-CALL_RING_TIMEOUT_MS) &&
        validCallSignal(signal.copy(turn=null,sharedInvite=null),now=signal.createdAt)

