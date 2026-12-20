package app.submarine.net

import app.submarine.core.*
import app.submarine.data.Repository
import kotlinx.coroutines.*
import org.json.JSONObject
import org.webrtc.*

data class RoomMember(val id:String,val name:String)

/** The original caller introduces the third participant. Media travels directly on all three legs. */
internal class CallRoom(
    private val call:CallState, private val repo:Repository, private val scope:CoroutineScope,
    private val makeLeg:(String,String,(CallSignal)->Unit,()->Unit,()->Unit,(JSONObject)->Unit)->ConferenceLeg,
    private val primary:(JSONObject)->Boolean, private val signal:(String,CallSignal)->Boolean,
    private val update:(RoomMember?,Boolean)->Unit, private val notice:(String)->Unit,
    private val lastPeerLeft: () -> Unit = {}
) {
    private var extra:ConferenceLeg?=null
    private var timeout:Job?=null
    private var introduced=false
    private var primaryGone = false
    private var extraMember: RoomMember? = null
    val canContinue get() = introduced && extra?.control?.isOpen == true
    val additionalLeg get() = extra.takeIf { introduced }
    private var requestedPeer:String?=null
    private var host=!call.incoming
    private var primaryPeer=call.peer
    private fun member(id:String)=RoomMember(id,repo.state.value.peers.find { it.id==id }?.displayName ?: "Участник")
    private fun msg(type:String)=JSONObject().put("t",type)
    fun invite(peer:String) {
        if(primaryGone || extra!=null || requestedPeer!=null || peer==primaryPeer || repo.state.value.peers.none { it.id==peer }) return
        if(!host) {
            requestedPeer=peer
            update(null,true)
            timeout=scope.launch {
                delay(CALL_RING_TIMEOUT_MS+5000)
                requestedPeer=null; update(null,false); notice("Нет ответа на запрос приглашения")
            }
            if(!primary(msg("invite").put("id",peer).put("sendFromContact",true))) remove("Канал звонка недоступен. Приглашение не отправлено")
            return
        }
        val id=newId()
        val leg=try {
            makeLeg(peer,id,{ s ->
                val sent=signal(peer,s.copy(conference=s.kind==CallSignalKind.OFFER))
                if(!sent && s.kind==CallSignalKind.OFFER) remove("Приглашение не отправлено. Канал связи с контактом недоступен")
            },{ extraLeft("Участник не подключился") },{},::fromExtra)
        } catch(_:Exception) {
            val reason="Не удалось подготовить соединение для участника"
            primary(msg("unavailable").put("reason",reason)); update(null,false); notice(reason)
            return
        }
        extra=leg; update(null,true)
        primary(msg("pending"))
        timeout=scope.launch { delay(CALL_RING_TIMEOUT_MS); remove("Время приглашения истекло") }
        leg.describe(true)
    }
    fun receiveDisk(peer:String,s:CallSignal):Boolean {
        val leg=extra ?: return false
        if(!host || leg.peer!=peer || leg.id!=s.callId) return false
        when(s.kind) {
            CallSignalKind.BUSY -> remove("Участник занят")
            CallSignalKind.END -> extraLeft(if(introduced) "Участник вышел из звонка" else "Участник завершил вызов до подключения")
            else -> leg.receive(s)
        }
        return true
    }
    private fun introduction(id:String,offer:Boolean)=msg("join").put("id",id).put("name",
        repo.state.value.peers.find {it.id==id}?.name ?: "Участник").put("offer",offer)
    private fun fromExtra(data:JSONObject) {
        val leg=extra ?: return
        when(data.optString("t")) {
            "hello" -> if(!introduced) {
                timeout?.cancel(); introduced=true
                leg.control.send(msg("hello").put("video",false))
                // Introduce the responder before the offerer. In-flight packets use the same ordered channel.
                leg.control.send(introduction(primaryPeer,false))
                primary(introduction(leg.peer,true))
                extraMember = member(leg.peer)
                update(extraMember,false)
            }
            "mesh" -> if(introduced && !primaryGone) primary(data)
            "depart" -> extraLeft("Участник вышел из звонка")
        }
    }
    fun fromPrimary(data:JSONObject) {
        if (primaryGone) return
        val type=data.optString("t")
        if (type == "peer-left") {
            if (extra?.peer == data.optString("id")) extraLeft("Участник вышел из звонка")
            return
        }
        if(host) {
            when(type) {
                "invite" -> {
                    val peer=data.optString("id")
                    if(extra!=null || peer==primaryPeer || peer==repo.identity.id || !peer.matches(Regex("[a-f0-9]{64}"))) {
                        primary(msg(if(data.optBoolean("sendFromContact")) "inviteRejected" else "unavailable"))
                    } else if(data.optBoolean("sendFromContact")) {
                        // The selecting phone owns the authenticated contact and can ring it directly.
                        host=false
                        if(primary(msg("inviteGranted").put("id",peer))) update(null,true)
                        else { host=true; notice("Не удалось подтвердить приглашение") }
                    } else if(repo.state.value.peers.any {it.id==peer}) invite(peer)
                    else primary(msg("unavailable"))
                }
                "mesh" -> if(introduced) extra?.control?.send(data)
            }
            return
        }
        when(type) {
            "inviteGranted" -> {
                val target=requestedPeer
                host=true
                timeout?.cancel(); requestedPeer=null
                if(target!=null && target==data.optString("id") && extra==null && repo.state.value.peers.any { it.id==target }) invite(target)
                else { primary(msg("unavailable")); update(null,false) }
            }
            "inviteRejected" -> if(requestedPeer!=null) {
                requestedPeer=null; timeout?.cancel()
                notice("Другое приглашение уже обрабатывается")
            }
            "pending" -> update(null,true)
            "unavailable","leave" -> {
                remove(null)
                if(type=="unavailable") notice(data.optString("reason").take(150).ifBlank { "Приглашение не подтверждено. Проверьте версию Submarine у собеседника" })
            }
            "join" -> {
                val peer=data.optString("id")
                if(extra!=null || !peer.matches(Regex("[a-f0-9]{64}")) || peer==repo.identity.id || peer==primaryPeer) return
                timeout?.cancel(); requestedPeer=null
                val leg=makeLeg(peer,newId(),{ s ->
                    primary(msg("mesh").put("k",s.kind.name).put("b",s.body).put("m",s.mid).put("l",s.line))
                },{ extraLeft("Связь с третьим участником потеряна") },{},::fromExtra)
                extra=leg; introduced=true
                extraMember = RoomMember(peer,repo.state.value.peers.find {it.id==peer}?.displayName ?: data.optString("name").take(64))
                update(extraMember,false)
                if(data.optBoolean("offer")) leg.describe(true)
            }
            "mesh" -> {
                val leg=extra ?: return
                val k=CallSignalKind.entries.find {it.name==data.optString("k")} ?: return
                val s=CallSignal(callId=leg.id,kind=k,body=data.optString("b"),mid=data.optString("m"),line=data.optInt("l"))
                if(validCallSignal(s) && k in listOf(CallSignalKind.OFFER,CallSignalKind.ANSWER,CallSignalKind.ICE)) leg.receive(s)
            }
        }
    }
    fun continueWithoutPrimary(): RoomMember? {
        if (primaryGone) return extraMember
        if (!canContinue) return null
        primaryGone = true
        // The extra leg is the other survivor's primary when we hosted their invitation.
        if (host) extra?.control?.send(msg("peer-left").put("id",primaryPeer))
        return extraMember
    }
    fun promoteSurvivor(): ConferenceLeg? {
        val leg = extra ?: return null
        if (!primaryGone) return null
        primaryPeer = leg.peer
        // Invitation legs keep the original caller. Mesh peers elect a caller by ID.
        host = host || repo.identity.id < leg.peer
        extra = null
        extraMember = null
        introduced = false
        primaryGone = false
        timeout?.cancel()
        requestedPeer = null
        return leg
    }

    fun notifyDeparture(includePrimary: Boolean = false) {
        if (!primaryGone && (introduced || includePrimary)) primary(msg("depart"))
        val leg = extra ?: return
        if (introduced) leg.control.send(msg("depart"))
        if (host) signal(leg.peer,CallSignal(callId=leg.id,kind=CallSignalKind.END))
    }
    private fun extraLeft(reason: String) {
        if (extra == null) return
        remove(reason, notifyExtra = false)
        if (primaryGone) lastPeerLeft()
    }
    private fun remove(reason:String?, notifyExtra:Boolean=true, notifyPrimary:Boolean=true) {
        val leg=extra
        extra=null; timeout?.cancel(); requestedPeer=null
        if(host && leg!=null) {
            if (notifyExtra) signal(leg.peer,CallSignal(callId=leg.id,kind=CallSignalKind.END))
            if (notifyPrimary && !primaryGone) primary(msg(if(introduced) "leave" else "unavailable").put("reason",reason.orEmpty()))
        }
        extraMember=null
        introduced=false; leg?.close(); update(null,false)
        if(reason!=null) notice(reason)
    }
    fun close()=remove(null,notifyExtra=false,notifyPrimary=false)
}
