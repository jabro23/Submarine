package app.submarine.net

import app.submarine.core.DirectMessagePriority
import kotlin.math.abs
import kotlin.math.max

internal fun waitForDirectWindow(ageMs:Long,active:Boolean):Boolean = active && ageMs in 0L..3_000L

internal enum class DirectRoute { WEBRTC,YGGDRASIL }

internal fun DirectMessagePriority.manualRoute():DirectRoute? = when(this) {
    DirectMessagePriority.AUTO -> null
    DirectMessagePriority.WEBRTC -> DirectRoute.WEBRTC
    DirectMessagePriority.YGGDRASIL -> DirectRoute.YGGDRASIL
}

private const val QUALITY_SAMPLE_TTL=60_000L
private const val ROUTE_SWITCH_CONFIRMATION=8_000L

data class DirectRouteQuality(val rttMs:Double,val jitterMs:Double,val measuredAt:Long,val failures:Int=0) {
    fun fresh(now:Long)=now-measuredAt in 0..QUALITY_SAMPLE_TTL
    val score:Double get()=rttMs+jitterMs+failures*500.0

    companion object {
        fun sample(previous:DirectRouteQuality?,rttMs:Int,now:Long):DirectRouteQuality {
            val old=previous?.takeIf { it.fresh(now) } ?: return DirectRouteQuality(rttMs.toDouble(),0.0,now)
            val rtt=rttMs.toDouble()
            return DirectRouteQuality(old.rttMs*.6+rtt*.4,old.jitterMs*.6+abs(rtt-old.rttMs)*.4,
                now,(old.failures-1).coerceAtLeast(0))
        }

        fun failed(previous:DirectRouteQuality?,now:Long):DirectRouteQuality {
            val old=previous?.takeIf { it.fresh(now) } ?: DirectRouteQuality(1_000.0,0.0,now)
            return old.copy(measuredAt=now,failures=(old.failures+1).coerceAtMost(4))
        }
    }
}

internal data class DirectRouteObservation(val available:Boolean,val quality:DirectRouteQuality?=null)

/** Retain a working route until a substantially better measurement is confirmed by another sample. */
internal class AutoDirectRouteSelector {
    private data class Choice(val route:DirectRoute,val challenger:DirectRoute?=null,val since:Long=0,val sampleAt:Long=0)
    private val choices=LinkedHashMap<String,Choice>()

    fun choose(peer:String,rtc:DirectRouteObservation,ygg:DirectRouteObservation,now:Long):DirectRoute? {
        if(!rtc.available && !ygg.available) {
            choices.remove(peer)
            return null
        }
        val previous=choices[peer]
        fun store(choice:Choice):DirectRoute {
            choices[peer]=choice
            if(choices.size>128) choices.remove(choices.keys.first())
            return choice.route
        }
        if(!rtc.available) return store(Choice(DirectRoute.YGGDRASIL))
        if(!ygg.available) return store(Choice(DirectRoute.WEBRTC))
        val rtcQuality=rtc.quality?.takeIf { it.fresh(now) }
        val yggQuality=ygg.quality?.takeIf { it.fresh(now) }
        val best=when {
            rtcQuality==null && yggQuality==null -> previous?.route ?: DirectRoute.WEBRTC
            rtcQuality==null -> DirectRoute.YGGDRASIL
            yggQuality==null -> DirectRoute.WEBRTC
            rtcQuality.score<=yggQuality.score -> DirectRoute.WEBRTC
            else -> DirectRoute.YGGDRASIL
        }
        if(previous==null) return store(Choice(best))
        if(best==previous.route) return store(Choice(previous.route))
        val current=if(previous.route==DirectRoute.WEBRTC) rtcQuality else yggQuality
        val alternative=if(best==DirectRoute.WEBRTC) rtcQuality else yggQuality
        if(alternative==null || current!=null && current.score-alternative.score<max(20.0,current.score*.2))
            return store(Choice(previous.route))
        val sampleAt=maxOf(current?.measuredAt ?: 0,alternative.measuredAt)
        if(previous.challenger!=best) return store(Choice(previous.route,best,now,sampleAt))
        if(now-previous.since>=ROUTE_SWITCH_CONFIRMATION && sampleAt>previous.sampleAt) return store(Choice(best))
        return previous.route
    }

    fun clear() { choices.clear() }
}

/** Keep one route responsible for pending messages to a peer during a handover. */
internal class DirectMessageClaims {
    private data class Claim(val peer:String,val route:DirectRoute)
    private val claims=mutableMapOf<String,Claim>()

    fun acquire(peer:String,event:String,route:DirectRoute):Boolean {
        if(event in claims || claims.values.any { it.peer==peer && it.route!=route }) return false
        claims[event]=Claim(peer,route)
        return true
    }
    fun release(event:String,route:DirectRoute) {
        if(claims[event]?.route==route) claims.remove(event)
    }
}

internal suspend fun sendPreferredDirectMessage(
    preferred:DirectRoute,webRtc:suspend ()->Boolean,yggdrasil:suspend ()->Boolean
):Boolean = if(preferred==DirectRoute.YGGDRASIL) yggdrasil() || webRtc() else webRtc() || yggdrasil()

internal fun DirectMessagePriority.prefersYggdrasil(directWebRtc:Boolean):Boolean =
    this==DirectMessagePriority.YGGDRASIL || this==DirectMessagePriority.AUTO && !directWebRtc

internal suspend fun sendPreferredDirectMessage(
    priority:DirectMessagePriority,webRtc:suspend ()->Boolean,yggdrasil:suspend ()->Boolean,directWebRtc:Boolean=false
):Boolean = if(priority.prefersYggdrasil(directWebRtc)) yggdrasil() || webRtc() else webRtc() || yggdrasil()
