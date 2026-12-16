package app.submarine.net

import android.content.Context
import android.os.SystemClock
import android.util.Base64
import app.submarine.BackgroundConnection
import app.submarine.Diagnostics
import app.submarine.core.*
import app.submarine.data.Repository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import org.json.JSONObject
import org.webrtc.*

internal const val INTERNET_SIGNAL_FILE="direct-link.bin"
internal const val INTERNET_PROBE_FILE="capabilities-direct-probe.bin"
internal const val INTERNET_PROOF_FILE="capabilities-direct-proof.bin"
internal const val DIRECT_READINESS_TTL=35_000L
private const val SIGNAL_LIFETIME=90_000L
private const val PROBE_RETRY_INTERVAL=60_000L
private const val NEGATIVE_RETRY_INTERVAL=45_000L
private const val RECOVERY_RETRY_INTERVAL=5_000L
private const val MAX_RETRY_INTERVAL=5*60_000L
private const val DIRECT_CONNECT_TIMEOUT=45_000L
private const val EMPTY_ICE_RETRIES=2
private const val EMPTY_ICE_RETRY_DELAY=650L
private const val BACKGROUND_GRACE=15_000L
private const val ICE_DISCONNECT_GRACE=12_000L
private const val DIRECT_KEEPALIVE=45_000L
private const val MAX_DIRECT_FRAME=30_000
private const val IDLE_TIMEOUT=300_000L

@Serializable internal data class InternetSignal(
    val session:String,val offer:Boolean,val createdAt:Long,val sdp:String,
    val readinessNonce:String=""
) {
    fun valid(now:Long=System.currentTimeMillis()):Boolean =
        validId(session) && validId(readinessNonce) && createdAt in (now-SIGNAL_LIFETIME)..(now+15_000) &&
            sdp.length in 1..24_000 && sdp.lineSequence().filter { it.startsWith("m=") }
                .toList().let { it.size==1 && it.single().startsWith("m=application ") }
}

@Serializable internal data class DirectReadiness(
    val nonce:String,val createdAt:Long,val available:Boolean?=null
) {
    fun valid(now:Long=System.currentTimeMillis()):Boolean =
        validId(nonce) && createdAt in (now-DIRECT_READINESS_TTL)..(now+10_000)

    fun confirms(probe:DirectReadiness,now:Long=System.currentTimeMillis()):Boolean =
        available==true && nonce==probe.nonce && valid(now) && probe.available==null && probe.valid(now)
}

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable private data class InternetFrame(
    val session:String,val event:Event?=null,val receipt:String?=null,val typing:Boolean?=null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val call:CallSignal?=null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val callReceipt:String?=null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val callData:String?=null
)

internal fun Event.canUseInternetMessages():Boolean = attachment==null && !isGroupInvitationNotice() &&
    (kind!=Kind.GROUP || isGroupWire("meshLine") || isGroupWire("meshReaction"))

/** Reuses the same event IDs, authenticated encryption and receipt path as the Disk mailbox. */
internal class InternetMessages(
    context:Context,private val repo:Repository,
    private val announce:(String,InternetSignal)->Unit,
    private val probePeer:(String,DirectReadiness)->Unit,
    private val online:(String,Boolean?)->Unit,
    private val connecting:(String)->Unit={},
    private val callOffer:(String,CallSignal)->String?={ _,_->null },
    private val reportRoute:(String,InternetLinkDetails)->Unit={ _,_-> },
    private val localReadiness:()->Boolean?=BackgroundConnection::directReadinessNow,
    private val elapsedNow:()->Long=SystemClock::elapsedRealtime
) {
    private val context=context.applicationContext
    private val servers=RtcServers(context)
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private val sessions=linkedMapOf<String,Session>()
    private val attempts=mutableMapOf<String,Long>()
    private val retryRounds=mutableMapOf<String,Int>()
    private val recoveryPeers=linkedMapOf<String,Long>()
    private val accepted=mutableMapOf<String,Pair<String,Long>>()
    private val pendingProbes=MutableStateFlow<Map<String,DirectReadiness>>(emptyMap())
    internal val probingPeers=pendingProbes.map { it.keys }.distinctUntilChanged()
    private val answeredProbes=mutableMapOf<String,DirectReadiness>()
    private val diskFallback=linkedMapOf<String,Long>()
    private val sending=kotlinx.coroutines.flow.MutableStateFlow<Set<String>>(emptySet())
    internal val inTransit: kotlinx.coroutines.flow.StateFlow<Set<String>> = sending
    private var factory:PeerConnectionFactory?=null
    private var focus:String?=null
    private var focusProbePending=false
    private var retryUnansweredFocus=false
    private var reconnectFocused=false
    private var resumePeer:String?=null
    private var typingUntil=0L
    private var backgroundSince:Long?=null
    private var nextRecoveryAt=0L

    fun focus(peer:String?)=scope.launch {
        if(focus!=peer) {
            focus?.let { sessions[it]?.sendTyping(false) }
            focus=peer
            focusProbePending=peer!=null && repo.state.value.directProbeOnOpen
            retryUnansweredFocus=focusProbePending
            reconnectFocused=false
            resumePeer=null
            typingUntil=0
            probeFocusedChat()
        }
    }

    suspend fun visibilityChanged(visible:Boolean)=withContext(Dispatchers.Main.immediate) {
        val now=elapsedNow()
        if(!visible) {
            if(backgroundSince==null) {
                backgroundSince=now
                resumePeer=focus?.takeIf { sessions[it]?.open==true } ?: resumePeer
            }
            focus?.let { sessions[it]?.sendTyping(false) }
            typingUntil=0
            pendingProbes.value=emptyMap()
            answeredProbes.clear()
            return@withContext
        }
        val paused=backgroundSince
        if(paused!=null && now-paused>=BACKGROUND_GRACE) sessions.values.toList().forEach { it.close() }
        backgroundSince=null
        val peer=focus
        if(peer!=null && peer !in sessions &&
            (peer==resumePeer || paused!=null && repo.state.value.directProbeOnOpen)) {
            attempts.remove(peer)
            retryRounds.remove(peer)
            reconnectFocused=peer==resumePeer
            focusProbePending=true
            retryUnansweredFocus=repo.state.value.directProbeOnOpen
            probeFocusedChat()
        }
        resumePeer=null
    }

    fun typing(peer:String,active:Boolean)=scope.launch {
        if(peer!=focus) return@launch
        typingUntil=if(active) elapsedNow()+DIRECT_TYPING_TTL_MS else 0
        sessions[peer]?.sendTyping(active && repo.state.value.sendTypingStatus)
    }

    fun inspect(peer:String)=scope.launch { sessions[peer]?.reportSelectedRoute() }

    fun cancelPendingAfterCall(peer:String)=scope.launch {
        pendingProbes.value-=peer
        answeredProbes.remove(peer)
        sessions[peer]?.takeUnless { it.open }?.close()
        recoveryPeers.remove(peer)
        if(peer==focus) reconnectFocused=false
        attempts[peer]=elapsedNow()+PROBE_RETRY_INTERVAL
    }

    suspend fun answerProbe(peer:String,probe:DirectReadiness):DirectReadiness? = withContext(Dispatchers.Main.immediate) {
        if(probe.available!=null || !probe.valid()) return@withContext null
        val available=if(BackgroundConnection.visible && configured(peer)) localReadiness() ?: return@withContext null else false
        val answer=DirectReadiness(probe.nonce,System.currentTimeMillis(),available)
        if(answer.available==true) { servers.warmUp(scope); answeredProbes[peer]=answer }
        answer
    }

    suspend fun acceptProof(peer:String,proof:DirectReadiness) = withContext(Dispatchers.Main.immediate) {
        val probe=pendingProbes.value[peer] ?: return@withContext
        if(!proof.valid() || proof.available==null || proof.nonce!=probe.nonce) return@withContext
        pendingProbes.value-=peer
        if(proof.available==false && retryRounds[peer]==1) attempts[peer]=elapsedNow()+NEGATIVE_RETRY_INTERVAL
        if(proof.confirms(probe) && canStart(peer)) {
            val session=create(peer,newId(),true,probe.nonce) ?: return@withContext
            sessions[peer]=session
            connecting(peer)
            Diagnostics.info { "direct messages: both peers ready, gathering ICE for offer" }
            session.describe()
        }
    }

    /** A signal fetched during a pause should be fetched again on return. */
    suspend fun accept(peer:String,signal:InternetSignal):Boolean = withContext(Dispatchers.Main.immediate) {
        if(!BackgroundConnection.visible || localReadiness()!=true) return@withContext false
        if(!enabled(peer) || !signal.valid()) return@withContext true
        Diagnostics.info { "direct messages: received ${if(signal.offer) "offer" else "answer"}" }
        val current=sessions[peer]
        if(!signal.offer) {
            if(current?.initiator==true && current.id==signal.session && current.readinessNonce==signal.readinessNonce &&
                !current.remoteSet) current.applyRemote(signal)
            else Diagnostics.info { "direct messages: no pending session for answer" }
            return@withContext true
        }
        val probe=answeredProbes[peer]
        if(probe==null || probe.nonce!=signal.readinessNonce || !probe.valid()) {
            Diagnostics.info { "direct messages: offer has no matching readiness proof" }
            return@withContext true
        }
        if(accepted[peer]?.first==signal.session || current?.id==signal.session ||
            (current?.initiator==true && !current.open && repo.identity.id<peer)) return@withContext true
        val now=elapsedNow()
        if(current!=null && !current.open && accepted[peer]?.second?.let { now-it<5_000 }==true) return@withContext true
        if(current==null && sessions.size>=2) return@withContext true
        val session=create(peer,signal.session,false,signal.readinessNonce) ?: return@withContext true
        answeredProbes.remove(peer)
        current?.close()
        sessions[peer]=session
        connecting(peer)
        accepted[peer]=signal.session to now
        session.applyRemote(signal)
        true
    }

    suspend fun dispatch(peer:String,event:Event):Boolean = withContext(Dispatchers.Main.immediate) {
        if(!BackgroundConnection.visible || !configured(peer)) return@withContext false
        val recentMessage=event.kind==Kind.MESSAGE && System.currentTimeMillis()-event.timestamp in 0..SIGNAL_LIFETIME
        if(recentMessage && event.canUseInternetMessages()) rememberRecoveryPeer(peer,event.timestamp)
        if(localReadiness()!=true) return@withContext false
        val session=sessions[peer]
        if(session==null) {
            if(recentMessage && event.canUseInternetMessages()) offer(peer)
            return@withContext false
        }
        if(!event.canUseInternetMessages()) return@withContext false
        session.sendEvent(event)
    }

    suspend fun dispatchCallOffer(peer:String,signal:CallSignal):Boolean = withContext(Dispatchers.Main.immediate) {
        if(!BackgroundConnection.visible || !enabled(peer) || signal.kind!=CallSignalKind.OFFER ||
            !validCallSignal(signal)) return@withContext false
        sessions[peer]?.sendCallOffer(signal)==true
    }

    suspend fun tick(uploaded:Set<String>)=withContext(Dispatchers.Main.immediate) {
        val state=repo.state.value
        val now=elapsedNow()
        val backgroundExpired=backgroundSince?.let { now-it>=BACKGROUND_GRACE }==true
        attempts.entries.removeAll { it.value<=now }
        recoveryPeers.entries.removeAll { it.value<=now || !configured(it.key) }
        retryRounds.keys.retainAll(recoveryPeers.keys)
        // Retry one lost probe on an open chat. An explicit negative answer stays idle.
        val probes=pendingProbes.value
        if(retryUnansweredFocus && probes[focus]?.valid()==false) {
            retryUnansweredFocus=false
            focusProbePending=true
        }
        if(probes.values.any { !it.valid() }) pendingProbes.value=probes.filterValues { it.valid() }
        answeredProbes.entries.removeAll { !it.value.valid() }
        for(session in sessions.values.toList()) {
            session.clearFinished(state.outbox,uploaded,now)
            when {
                !enabled(session.peer) || backgroundExpired -> session.close()
                session.disconnectedAt?.let { now-it>=ICE_DISCONNECT_GRACE }==true -> session.close(reconnect=true)
                now-session.activityAt>(if(session.open) IDLE_TIMEOUT else DIRECT_CONNECT_TIMEOUT) -> {
                    if(!session.open) Diagnostics.info { "direct messages: signaling or ICE timed out" }
                    session.close()
                }
                session.open && session.peer==focus && BackgroundConnection.visible -> session.keepAlive(now)
            }
        }
        if(!state.internetMessages || !BackgroundConnection.visible) return@withContext
        probeFocusedChat()
        if(localReadiness()==true && now>=nextRecoveryAt) {
            val candidates=recoveryPeers.keys
            val peer=focus?.takeIf { it in candidates && canProbe(it,now) }
                ?: candidates.lastOrNull { canProbe(it,now) }
            if(peer!=null) {
                nextRecoveryAt=now+RECOVERY_RETRY_INTERVAL
                offer(peer)
            }
        }
        diskFallback.entries.removeAll { it.key !in state.outbox || it.value<=now }
        if(state.outbox.isEmpty() || sessions.values.none { it.open }) return@withContext
        val directSessions=sessions.values.filter { it.open }.associateBy { it.peer }
        for(event in state.outbox.asSequence().filterNot { it in uploaded }.mapNotNull { state.events.eventById(it) }.filter { it.canUseInternetMessages() }) {
            directSessions[event.chatId]?.sendEvent(event)
        }
    }

    fun stop(preserveRecovery:Boolean=false,preserveResume:Boolean=false)=scope.launch {
        // The foreground transport also stops entirely when background reception is disabled.
        resumePeer=if(preserveResume) focus?.takeIf { sessions[it]?.open==true } ?: resumePeer else null
        sessions.values.toList().forEach { it.close() }
        attempts.clear()
        retryRounds.clear()
        if(!preserveRecovery) recoveryPeers.clear()
        nextRecoveryAt=0L
        pendingProbes.value=emptyMap()
        answeredProbes.clear()
        diskFallback.clear()
        if(!preserveResume) backgroundSince=null
        reconnectFocused=false
        factory?.dispose()
        factory=null
    }

    private fun configured(peer:String):Boolean {
        val state=repo.state.value
        return state.internetMessages && state.diskUrl.isNotEmpty() &&
            state.peers.any { it.id==peer && it.diskUrl.isNotEmpty() && it.encryptionKey.isNotEmpty() }
    }
    private fun enabled(peer:String)=localReadiness()==true && configured(peer)

    private fun canStart(peer:String)=enabled(peer) && BackgroundConnection.visible && peer !in sessions && sessions.size<2
    private fun canProbe(peer:String,now:Long)=canStart(peer) && pendingProbes.value[peer]?.valid()!=true && (attempts[peer] ?: 0L)<=now

    private fun probeFocusedChat() {
        val peer=focus ?: return
        if(!reconnectFocused && (!focusProbePending || !repo.state.value.directProbeOnOpen)) return
        if(peer in sessions || pendingProbes.value[peer]?.valid()==true) {
            focusProbePending=false
            reconnectFocused=false
        } else if(canProbe(peer,elapsedNow())) {
            offer(peer)
            focusProbePending=false
            reconnectFocused=false
        }
    }

    private fun rememberRecoveryPeer(peer:String,timestamp:Long) {
        val remaining=(SIGNAL_LIFETIME-(System.currentTimeMillis()-timestamp)).coerceIn(0L,SIGNAL_LIFETIME)
        recoveryPeers.remove(peer)
        recoveryPeers[peer]=elapsedNow()+remaining
        if(recoveryPeers.size>6) {
            val oldest=recoveryPeers.keys.first()
            recoveryPeers.remove(oldest)
            retryRounds.remove(oldest)
        }
    }

    private fun offer(peer:String) {
        val now=elapsedNow()
        if(!canProbe(peer,now)) return
        val round=((retryRounds[peer] ?: 0)+1).coerceAtMost(4)
        retryRounds[peer]=round
        attempts[peer]=now+minOf(MAX_RETRY_INTERVAL,PROBE_RETRY_INTERVAL shl (round-1))
        val probe=DirectReadiness(newId(),System.currentTimeMillis())
        pendingProbes.value+=peer to probe
        servers.warmUp(scope)
        Diagnostics.info { "direct messages: requested peer readiness" }
        probePeer(peer,probe)
    }

    private fun create(peer:String,id:String,initiator:Boolean,readinessNonce:String,iceRetry:Int=0):Session? = try {
        check(enabled(peer))
        val current=factory ?: run {
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions())
            PeerConnectionFactory.builder().createPeerConnectionFactory().also { factory=it }
        }
        Session(peer,id,initiator,readinessNonce,current,iceRetry)
    } catch(e:Exception) {
        Diagnostics.warning { "direct messages: WebRTC initialization failed (${e.javaClass.simpleName})" }
        null
    } catch(e:LinkageError) {
        Diagnostics.warning { "direct messages: WebRTC unavailable (${e.javaClass.simpleName})" }
        null
    }

    private inner class Session(val peer:String,val id:String,val initiator:Boolean,val readinessNonce:String,
        factory:PeerConnectionFactory,private val iceRetry:Int) {
        private var live=true
        var open=false
            private set
        var remoteSet=false
            private set
        var activityAt=elapsedNow()
            private set
        var disconnectedAt:Long?=null
            private set
        private var settingRemote=false
        private var localSet=false
        private var announced=false
        private var remoteOffer:InternetSignal?=null
        private var emptyIceRetry:Job?=null
        private var typingSentAt=0L
        private var typingSent=false
        private var connectedAt=0L
        private var keepAliveAt=0L
        private var usesRelay:Boolean=false
        private val waiting=linkedMapOf<String,Long>()
        private val waitingCalls=linkedMapOf<String,CompletableDeferred<Boolean>>()
        private val connection=checkNotNull(factory.createPeerConnection(
            PeerConnection.RTCConfiguration(servers.ordered().map {
                PeerConnection.IceServer.builder(it).createIceServer()
            }).apply { sdpSemantics=PeerConnection.SdpSemantics.UNIFIED_PLAN },
            object:PeerConnection.Observer {
                override fun onIceGatheringChange(state:PeerConnection.IceGatheringState) {
                    if(state==PeerConnection.IceGatheringState.COMPLETE) post(::publish)
                }
                override fun onIceConnectionChange(state:PeerConnection.IceConnectionState) {
                    Diagnostics.info { "direct messages: ICE $state" }
                    post {
                        when(state) {
                            PeerConnection.IceConnectionState.DISCONNECTED -> {
                                if(disconnectedAt==null) disconnectedAt=elapsedNow()
                            }
                            PeerConnection.IceConnectionState.CONNECTED,PeerConnection.IceConnectionState.COMPLETED -> disconnectedAt=null
                            PeerConnection.IceConnectionState.FAILED,PeerConnection.IceConnectionState.CLOSED -> close(reconnect=true)
                            else -> Unit
                        }
                    }
                }
                override fun onSignalingChange(state:PeerConnection.SignalingState) {}
                override fun onIceConnectionReceivingChange(receiving:Boolean) {}
                override fun onIceCandidate(candidate:IceCandidate) { servers.candidate(candidate) }
                override fun onIceCandidatesRemoved(candidates:Array<out IceCandidate>) {}
                override fun onAddStream(stream:MediaStream) {}
                override fun onRemoveStream(stream:MediaStream) {}
                override fun onDataChannel(channel:DataChannel) {}
                override fun onRenegotiationNeeded() {}
            }))
        private val control=CallControl(scope,connection,opened={
            if(live && enabled(peer)) {
                open=true
                activityAt=elapsedNow()
                connectedAt=activityAt
                keepAliveAt=activityAt
                retryRounds.remove(peer)
                Diagnostics.info { "direct messages: data channel opened" }
                online(peer,false)
                reportSelectedRoute()
                if(focus==peer && typingUntil>activityAt && repo.state.value.sendTypingStatus) sendTyping(true)
            } else if(live) close()
        },received={ payload -> scope.launch { receive(payload) } })

        private fun post(action:()->Unit) { scope.launch { if(live) action() } }

        fun reportSelectedRoute() {
            if(!live || !open) return
            connection.getStats { report ->
                val stats=report.statsMap
                val selected=stats.values.firstOrNull { it.type=="transport" }?.members?.get("selectedCandidatePairId") as? String
                val pair=selected?.let(stats::get) ?: stats.values.firstOrNull {
                    it.type=="candidate-pair" && it.members["state"]=="succeeded" && it.members["nominated"]==true
                } ?: return@getStats
                val local=(pair.members["localCandidateId"] as? String)?.let(stats::get)?.members
                val remote=(pair.members["remoteCandidateId"] as? String)?.let(stats::get)?.members
                val localType=local?.get("candidateType") as? String
                val remoteType=remote?.get("candidateType") as? String
                val protocol=(local?.get("protocol") as? String)?.lowercase()?.takeIf { it in setOf("udp","tcp") }
                val rtt=(pair.members["currentRoundTripTime"] as? Number)?.toDouble()
                    ?.takeIf { it.isFinite() && it>=0.0 && it<=120.0 }?.let { kotlin.math.round(it*1000).toInt() }
                val relayed=if(localType==null || remoteType==null) null else localType=="relay" || remoteType=="relay"
                post {
                    Diagnostics.info { "direct messages: selected route local=$localType remote=$remoteType" }
                    if(relayed!=null) usesRelay=relayed
                    reportRoute(peer,InternetLinkDetails(protocol,relayed,rtt))
                }
            }
        }

        fun describe() {
            if(!enabled(peer)) { close(); return }
            val observer=observer(created={ sdp ->
                connection.setLocalDescription(observer(set={
                    localSet=true
                    if(connection.iceGatheringState()==PeerConnection.IceGatheringState.COMPLETE) publish()
                    else scope.launch { delay(7_000); if(live) publish() }
                }),sdp)
            })
            if(initiator) connection.createOffer(observer,MediaConstraints()) else connection.createAnswer(observer,MediaConstraints())
        }

        fun applyRemote(signal:InternetSignal) {
            if(!enabled(peer)) { close(); return }
            if(settingRemote || remoteSet) return
            if(signal.offer) remoteOffer=signal
            settingRemote=true
            val type=if(signal.offer) SessionDescription.Type.OFFER else SessionDescription.Type.ANSWER
            connection.setRemoteDescription(observer(set={
                remoteSet=true
                if(signal.offer) describe()
            }),SessionDescription(type,signal.sdp))
        }

        private fun observer(created:(SessionDescription)->Unit={},set:()->Unit={})=object:SdpObserver {
            override fun onCreateSuccess(sdp:SessionDescription)=post { created(sdp) }
            override fun onSetSuccess()=post(set)
            override fun onCreateFailure(reason:String)=post {
                Diagnostics.warning { "direct messages: could not create SDP" }
                close()
            }
            override fun onSetFailure(reason:String)=post {
                Diagnostics.warning { "direct messages: could not apply SDP" }
                close()
            }
        }

        private fun publish() {
            if(!enabled(peer)) { close(); return }
            if(!localSet || announced) return
            val sdp=connection.localDescription?.description ?: return
            val candidates=sdp.lineSequence().filter { it.startsWith("a=candidate:") }.toList()
            if(candidates.isEmpty()) {
                retryEmptyIce()
                return
            }
            val signal=InternetSignal(id,initiator,System.currentTimeMillis(),sdp,readinessNonce)
            if(!signal.valid()) { close(); return }
            announced=true
            remoteOffer=null
            emptyIceRetry?.cancel()
            emptyIceRetry=null
            Diagnostics.info {
                val hosts=candidates.count { " typ host " in it }
                val reflexive=candidates.count { " typ srflx " in it }
                val udp=candidates.count { it.split(' ',limit=4).getOrNull(2).equals("udp",ignoreCase=true) }
                "direct messages: ICE ready host=$hosts srflx=$reflexive udp=$udp"
            }
            announce(peer,signal)
        }

        private fun retryEmptyIce() {
            if(emptyIceRetry!=null) return
            if(iceRetry>=EMPTY_ICE_RETRIES) {
                Diagnostics.info { "direct messages: no ICE candidates after local retries" }
                close()
                return
            }
            emptyIceRetry=scope.launch {
                delay(EMPTY_ICE_RETRY_DELAY*(iceRetry+1))
                emptyIceRetry=null
                if(!live || announced || sessions[peer]!==this@Session) return@launch
                if(!enabled(peer) || !BackgroundConnection.visible) { close(); return@launch }
                if(connection.localDescription?.description?.lineSequence()?.any { it.startsWith("a=candidate:") }==true) {
                    publish()
                    return@launch
                }
                val offer=remoteOffer
                if(!initiator && offer==null) { close(); return@launch }
                val replacement=create(peer,id,initiator,readinessNonce,iceRetry+1)
                if(replacement==null) { close(); return@launch }
                replacement.activityAt=activityAt
                sessions[peer]=replacement
                close()
                Diagnostics.info { "direct messages: restarting empty ICE gathering, attempt=${iceRetry+2}" }
                if(offer!=null) replacement.applyRemote(offer) else replacement.describe()
            }
        }

        fun sendEvent(event:Event):Boolean {
            if(!open || event.id in diskFallback) return false
            val now=elapsedNow()
            waiting[event.id]?.let { sentAt ->
                if(now-sentAt<3_000) return true
                waiting.remove(event.id)
                sending.value=sending.value-event.id
                diskFallback[event.id]=now+15_000
                return false
            }
            if(waiting.size>=4) return false
            if(!send(InternetFrame(id,event=event))) return false
            waiting[event.id]=now
            sending.value=sending.value+event.id
            activityAt=now
            return true
        }

        fun clearFinished(outbox:Collection<String>,uploaded:Set<String>,now:Long) {
            val finished=waiting.filter { (id,sentAt) -> id !in outbox || id in uploaded || now-sentAt>=3_000 }.keys
            if(finished.isEmpty()) return
            for(id in finished) {
                waiting.remove(id)
                if(id in outbox && id !in uploaded) diskFallback[id]=now+15_000
            }
            sending.value=sending.value-finished
        }

        fun sendTyping(active:Boolean) {
            if(!open) return
            val now=elapsedNow()
            if(active==typingSent && (!active || now-typingSentAt<1_500)) return
            if(send(InternetFrame(id,typing=active))) {
                typingSent=active
                typingSentAt=now
                activityAt=now
            }
        }

        fun keepAlive(now:Long) {
            if(disconnectedAt!=null || now-maxOf(activityAt,keepAliveAt)<DIRECT_KEEPALIVE) return
            keepAliveAt=now
            if(send(InternetFrame(id))) activityAt=now
        }

        suspend fun sendCallOffer(signal:CallSignal):Boolean {
            if(!live || !open || waitingCalls.size>=4 || signal.id in waitingCalls) return false
            val receipt=CompletableDeferred<Boolean>()
            waitingCalls[signal.id]=receipt
            return try {
                if(!send(InternetFrame(id,call=signal,callData=signal.sharedInvite?.wireData()))) false
                else {
                    activityAt=elapsedNow()
                    withTimeoutOrNull(1_500L) { receipt.await() }==true
                }
            } finally { waitingCalls.remove(signal.id) }
        }

        private fun send(frame:InternetFrame):Boolean {
            if(!enabled(peer)) return false
            val recipient=repo.state.value.peers.find { it.id==peer } ?: return false
            return try {
                val plaintext=codec.encodeToString(frame).toByteArray()
                if(plaintext.size>MAX_DIRECT_FRAME) return false
                val content=Base64.encodeToString(repo.cloudCrypto.encrypt(recipient,plaintext),Base64.NO_WRAP)
                control.send(JSONObject().put("sealed",content))
            } catch(_:Exception) { false }
        }

        private suspend fun receive(payload:JSONObject) {
            if(!live || !enabled(peer)) return
            try {
                val recipient=repo.state.value.peers.find { it.id==peer } ?: return
                val content=payload.optString("sealed")
                if(content.length !in 1..48_000) return
                val frame=codec.decodeFromString<InternetFrame>(repo.cloudCrypto.decrypt(
                    recipient,Base64.decode(content,Base64.NO_WRAP)).decodeToString())
                if(frame.session!=id || !live) return
                activityAt=elapsedNow()
                frame.typing?.let {
                    Diagnostics.info { "direct messages: typing ${if(it) "started" else "stopped"}" }
                    online(peer,it)
                }
                frame.call?.takeIf { it.kind==CallSignalKind.OFFER }?.let { offer ->
                    val decoded=Packet(name=recipient.name,status=recipient.status,call=offer,data=frame.callData).callWithInvitation()
                    if(decoded!=null && validCallSignal(decoded)) {
                        callOffer(peer,decoded)?.let { accepted -> send(InternetFrame(id,callReceipt=accepted)) }
                    }
                }
                frame.callReceipt?.let { waitingCalls[it]?.complete(true) }
                frame.event?.takeIf { it.canUseInternetMessages() && it.origin==peer }?.let { event ->
                    val receipt=repo.receive(peer,Packet(name=recipient.name,status=recipient.status,event=event)).acknowledgment
                    if(live && receipt!=null) send(InternetFrame(id,receipt=receipt))
                }
                frame.receipt?.takeIf { waiting.containsKey(it) }?.let { receipt ->
                    repo.state.value.events.find { it.id==receipt && it.chatId==peer && it.origin==repo.identity.id &&
                        it.id in repo.state.value.outbox }?.let {
                        repo.acknowledge(it,if(usesRelay) MessageRoute.WEBRTC_RELAY else MessageRoute.WEBRTC)
                    }
                    waiting.remove(receipt)
                    sending.value=sending.value-receipt
                }
            } catch(e:CancellationException) { throw e }
            catch(_:Exception) { /* Keep the sender's event eligible for cloud delivery. */ }
        }

        fun close(reconnect:Boolean=false) {
            if(!live) return
            live=false
            emptyIceRetry?.cancel()
            emptyIceRetry=null
            waitingCalls.values.forEach { it.complete(false) }
            if(sessions[peer]===this) {
                sessions.remove(peer)
                online(peer,null)
                val now=elapsedNow()
                if(open && now-connectedAt>=RECOVERY_RETRY_INTERVAL && enabled(peer)) {
                    attempts[peer]=now+RECOVERY_RETRY_INTERVAL
                    if(reconnect && peer==focus && BackgroundConnection.visible) reconnectFocused=true
                }
            }
            waiting.keys.forEach { diskFallback[it]=elapsedNow()+15_000 }
            sending.value=sending.value-waiting.keys
            waiting.clear()
            control.close()
            connection.close()
            connection.dispose()
        }
    }
}
