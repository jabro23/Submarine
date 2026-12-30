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
internal const val DIRECT_CLOCK_SKEW=60_000L
private const val SIGNAL_LIFETIME=90_000L
private const val ACTIVE_PROBE_INTERVAL=5*60_000L
private const val IDLE_PROBE_INTERVAL=10*60_000L
private const val FOCUSED_RECOVERY_WINDOW=120_000L
private const val MAX_FAST_PROBE_RETRIES=5
private const val RECOVERY_RETRY_INTERVAL=5_000L
private const val DIRECT_CONNECT_TIMEOUT=45_000L
private const val EMPTY_ICE_RETRIES=2
private const val EMPTY_ICE_RETRY_DELAY=650L
private const val BACKGROUND_GRACE=15_000L
private const val ICE_DISCONNECT_GRACE=12_000L
private const val DIRECT_KEEPALIVE=45_000L
private const val MAX_DIRECT_FRAME=30_000
private const val ATTACHMENT_CHUNK_BYTES=16*1024
private const val ATTACHMENT_STREAM_TIMEOUT=45_000L

@Serializable internal data class YggRtcControl(val readiness:DirectReadiness?=null,val signal:InternetSignal?=null) {
    val id:String? get()=readiness?.nonce ?: signal?.session
    fun validRemote():Boolean = (readiness!=null) != (signal!=null) &&
        (readiness?.validRemote() ?: signal?.validRemote() ?: false)
}

@Serializable private data class DirectAttachmentStart(val event:String,val size:Int,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val album:Boolean=false)
@Serializable private data class DirectDiskReceipts(val nonce:String,val events:List<String>)

private class DirectAttachmentStream(val event:String,val bytes:ByteArray,val started:Long) {
    var received=0
}

internal fun directProbeInterval(active:Boolean,focusedRecovery:Boolean=false,failures:Int=0):Long =
    if(focusedRecovery && failures in 1..MAX_FAST_PROBE_RETRIES) (2_000L shl (failures-1)).coerceAtMost(30_000L)
    else if(active) ACTIVE_PROBE_INTERVAL else IDLE_PROBE_INTERVAL

internal fun directProbeDue(last:Long?,now:Long,active:Boolean,focusedRecovery:Boolean=false,failures:Int=0):Boolean =
    last==null || now-last>=directProbeInterval(active,focusedRecovery,failures)

@Serializable internal data class InternetSignal(
    val session:String,val offer:Boolean,val createdAt:Long,val sdp:String,
    val readinessNonce:String=""
) {
    fun valid(now:Long=System.currentTimeMillis()):Boolean = validWithin(now,0)

    fun validRemote(now:Long=System.currentTimeMillis()):Boolean = validWithin(now,DIRECT_CLOCK_SKEW)

    private fun validWithin(now:Long,clockSkew:Long):Boolean =
        validId(session) && validId(readinessNonce) && createdAt in (now-SIGNAL_LIFETIME-clockSkew)..(now+maxOf(15_000L,clockSkew)) &&
            sdp.length in 1..24_000 && sdp.lineSequence().filter { it.startsWith("m=") }
                .toList().let { it.size==1 && it.single().startsWith("m=application ") }
}

@Serializable internal data class DirectReadiness(
    val nonce:String,val createdAt:Long,val available:Boolean?=null
) {
    fun valid(now:Long=System.currentTimeMillis()):Boolean = validWithin(now,0)

    fun validRemote(now:Long=System.currentTimeMillis()):Boolean = validWithin(now,DIRECT_CLOCK_SKEW)

    private fun validWithin(now:Long,clockSkew:Long):Boolean =
        validId(nonce) && createdAt in (now-DIRECT_READINESS_TTL-clockSkew)..(now+maxOf(10_000L,clockSkew))

    fun confirms(probe:DirectReadiness,now:Long=System.currentTimeMillis()):Boolean =
        available==true && nonce==probe.nonce && validRemote(now) && probe.available==null && probe.valid(now)

    fun canAcceptOffer(now:Long=System.currentTimeMillis()):Boolean =
        available==true && createdAt in (now-SIGNAL_LIFETIME)..(now+10_000)
}

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable private data class InternetFrame(
    val session:String,val event:Event?=null,val receipt:String?=null,val typing:Boolean?=null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val chatOpen:Boolean?=null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val chatIdlePolicy:ChatIdlePolicy?=null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val call:CallSignal?=null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val callReceipt:String?=null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val callData:String?=null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val groupDiskReady:String?=null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val attachmentCapability:Boolean?=null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val attachmentStart:DirectAttachmentStart?=null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val attachmentReady:String?=null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val diskReceipts:DirectDiskReceipts?=null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val diskReceiptsConfirmed:String?=null
)

internal fun Event.isDirectGroupTraffic():Boolean = attachment==null &&
    (isGroupWire("meshLine") || isGroupWire("meshReaction") || isGroupWire("meshAlbumCancel"))

internal fun Event.canUseInternetMessages():Boolean = attachment==null && !isGroupInvitationNotice() &&
    (kind!=Kind.GROUP || isDirectGroupTraffic())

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
    private val elapsedNow:()->Long=SystemClock::elapsedRealtime,
    private val onGroupDiskReady:(String)->Unit={},
    private val retainBackgroundLink:()->Boolean={ BackgroundConnection.active.value || BackgroundConnection.directServiceActive.value },
    private val allowProbe:(String)->Boolean={ true },
    private val claims:DirectMessageClaims=DirectMessageClaims(),
    private val reportDeliveryFailure:(String)->Unit={},
    private val probeAlternative:(String)->Boolean={ false }
) {
    private val context=context.applicationContext
    private val servers=RtcServers(context)
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private val sessions=linkedMapOf<String,Session>()
    private val attempts=mutableMapOf<String,Long>()
    private val probeFailures=mutableMapOf<String,Int>()
    private var lastFocusedMessage:Pair<String,Long>?=null
    private val recoveryPeers=linkedMapOf<String,Long>()
    private val accepted=mutableMapOf<String,Pair<String,Long>>()
    private val pendingProbes=MutableStateFlow<Map<String,DirectReadiness>>(emptyMap())
    internal val probingPeers=pendingProbes.map { it.keys }.distinctUntilChanged()
    private val answeredProbes=mutableMapOf<String,DirectReadiness>()
    private val diskFallback=linkedMapOf<String,Long>()
    private val sending=kotlinx.coroutines.flow.MutableStateFlow<Set<String>>(emptySet())
    private val attachmentReceiving=kotlinx.coroutines.sync.Semaphore(1)
    private val attachmentSending=kotlinx.coroutines.sync.Semaphore(1)
    private val successfulConnections=mutableMapOf<String,Long>()
    internal val inTransit: kotlinx.coroutines.flow.StateFlow<Set<String>> = sending
    private var factory:PeerConnectionFactory?=null
    private var focus:String?=null
    private var focusProbePending=false
    private var reconnectFocused=false
    private var resumePeer:String?=null
    private var typingUntil=0L
    private var backgroundSince:Long?=null
    private var nextRecoveryAt=0L

    fun focus(peer:String?)=scope.launch {
        if(focus!=peer) {
            val previous=focus
            previous?.let { sessions[it]?.sendTyping(false) }
            focus=peer
            previous?.let { sessions[it]?.announceFocus(elapsedNow()) }
            peer?.let { sessions[it]?.announceFocus(elapsedNow()) }
            focusProbePending=peer!=null && repo.state.value.directProbeOnOpen
            reconnectFocused=peer!=null && peer !in sessions && successfulConnections[peer]?.let { elapsedNow()-it<15*60_000L }==true
            if(reconnectFocused && peer!=null && (attempts[peer]?.let { elapsedNow()-it>=10_000L }!=false)) attempts.remove(peer)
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
            sessions.values.forEach { it.announceFocus(now) }
            typingUntil=0
            pendingProbes.value=emptyMap()
            answeredProbes.clear()
            return@withContext
        }
        val paused=backgroundSince
        if(paused!=null && now-paused>=BACKGROUND_GRACE) sessions.values.toList()
            .filterNot { it.canStayInBackground() }.forEach { it.close() }
        backgroundSince=null
        if(paused!=null) sessions.values.forEach { it.announceFocus(now) }
        val peer=focus
        if(peer!=null && peer !in sessions &&
            (peer==resumePeer || paused!=null && repo.state.value.directProbeOnOpen)) {
            reconnectFocused=peer==resumePeer
            focusProbePending=true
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
        attempts[peer]=elapsedNow()
        probeFailures[peer]=MAX_FAST_PROBE_RETRIES+1
    }

    suspend fun answerProbe(peer:String,probe:DirectReadiness):DirectReadiness? = withContext(Dispatchers.Main.immediate) {
        if(probe.available!=null || !probe.validRemote()) return@withContext null
        val available=if(BackgroundConnection.visible && configured(peer)) localReadiness() ?: return@withContext null else false
        val answer=DirectReadiness(probe.nonce,System.currentTimeMillis(),available)
        if(answer.available==true) {
            answeredProbes[peer]?.takeIf { it.nonce==probe.nonce }?.let { return@withContext it }
            attempts.remove(peer)
            probeFailures.remove(peer)
            servers.warmUp(scope)
            answeredProbes[peer]=answer
        }
        answer
    }

    suspend fun acceptProof(peer:String,proof:DirectReadiness) = withContext(Dispatchers.Main.immediate) {
        val probe=pendingProbes.value[peer] ?: return@withContext
        if(!proof.validRemote() || proof.available==null || proof.nonce!=probe.nonce) return@withContext
        pendingProbes.value-=peer
        if(proof.confirms(probe) && canStart(peer)) {
            val session=create(peer,newId(),true,probe.nonce) ?: run { deferProbe(peer); return@withContext }
            sessions[peer]=session
            connecting(peer)
            Diagnostics.info { "direct messages: both peers ready, gathering ICE for offer" }
            session.describe()
        } else deferProbe(peer)
    }

    /** A signal fetched during a pause should be fetched again on return. */
    suspend fun accept(peer:String,signal:InternetSignal):Boolean = withContext(Dispatchers.Main.immediate) {
        if(!BackgroundConnection.visible || localReadiness()!=true) return@withContext false
        if(!enabled(peer) || !signal.validRemote()) return@withContext true
        Diagnostics.info { "direct messages: received ${if(signal.offer) "offer" else "answer"}" }
        val current=sessions[peer]
        if(!signal.offer) {
            if(current?.initiator==true && current.id==signal.session && current.readinessNonce==signal.readinessNonce &&
                !current.remoteSet) current.applyRemote(signal)
            else Diagnostics.info { "direct messages: no pending session for answer" }
            return@withContext true
        }
        val probe=answeredProbes[peer]
        if(probe==null || probe.nonce!=signal.readinessNonce || !probe.canAcceptOffer()) {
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
        attempts[peer]=now
        current?.close()
        sessions[peer]=session
        connecting(peer)
        accepted[peer]=signal.session to now
        session.applyRemote(signal)
        true
    }

    suspend fun dispatch(peer:String,event:Event):Boolean = withContext(Dispatchers.Main.immediate) {
        if(!configured(peer) || !BackgroundConnection.visible && sessions[peer]?.canStayInBackground()!=true)
            return@withContext false
        val recentMessage=event.kind==Kind.MESSAGE && System.currentTimeMillis()-event.timestamp in 0..SIGNAL_LIFETIME
        if(recentMessage && event.canUseInternetMessages()) rememberRecoveryPeer(peer,event.timestamp)
        if(localReadiness()!=true) return@withContext false
        val session=sessions[peer]
        if(session==null) {
            if(recentMessage && event.canUseInternetMessages()) offer(peer)
            return@withContext false
        }
        if(!event.canUseInternetMessages()) return@withContext false
        // A newly typed message must not jump ahead of older pending messages for this peer.
        val state=repo.state.value
        for(pending in state.outbox.asSequence().mapNotNull(state.events::eventById).filter { it.chatId==peer && it.kind!=Kind.GROUP && it.canUseInternetMessages() }) {
            if(pending.id==event.id) return@withContext session.sendEvent(event)
            // The older event already has its own cloud fallback. Do not cascade
            // that decision to subsequent messages on a healthy channel.
            if(pending.id !in diskFallback && !session.sendEvent(pending) && pending.id !in diskFallback)
                return@withContext false
        }
        session.sendEvent(event)
    }

    internal suspend fun attachmentRouteToken(peer:String):String?=withContext(Dispatchers.Main.immediate) {
        sessions[peer]?.takeIf { it.canTransferAttachments() }?.id
    }

    internal suspend fun sendAttachment(peer:Peer,event:Event):DirectAttachmentAttempt = withContext(Dispatchers.Main.immediate) {
        val file=event.attachment ?: return@withContext DirectAttachmentAttempt.UNAVAILABLE
        val session=sessions[peer.id]?.takeIf { it.canTransferAttachments() } ?: return@withContext DirectAttachmentAttempt.UNAVAILABLE
        val snapshot=repo.state.value
        if(event.id in snapshot.delivered) return@withContext DirectAttachmentAttempt.DELIVERED
        if(event.kind !in setOf(Kind.MESSAGE,Kind.EDIT) || event.chatId!=peer.id || event.id !in snapshot.outbox ||
            snapshot.peers.none { it.id==peer.id } || file.size !in 1..MAX_ATTACHMENT) return@withContext DirectAttachmentAttempt.UNAVAILABLE
        if(!attachmentSending.tryAcquire()) return@withContext DirectAttachmentAttempt.BUSY
        try {
            val sealed=withContext(Dispatchers.IO) {
                val bytes=repo.attachmentBytes(repo.identity.id,file)
                val packet=Packet(name=snapshot.name,status=snapshot.publishedStatus(),event=event,data=Base64.encodeToString(bytes,Base64.NO_WRAP))
                repo.cloudCrypto.encrypt(peer,codec.encodeToString(packet).encodeToByteArray())
            }
            if(session.sendAttachment(event,sealed) || event.id in repo.state.value.delivered) DirectAttachmentAttempt.DELIVERED
            else DirectAttachmentAttempt.FAILED
        } catch(e:CancellationException) { throw e } catch(_:Exception) { DirectAttachmentAttempt.FAILED }
        finally { attachmentSending.release() }
    }

    suspend fun sendDiskReceipts(peer:String,ids:List<String>):Boolean = withContext(Dispatchers.Main.immediate) {
        sessions[peer]?.sendDiskReceipts(ids)==true
    }

    suspend fun announceGroupDiskReady(peer:String,group:String):Boolean = withContext(Dispatchers.Main.immediate) {
        if(!repo.state.value.canNotifyGroupDisk(repo.identity.id,peer,group)) return@withContext false
        sessions[peer]?.sendGroupDiskReady(group)==true
    }

    suspend fun dispatchCallOffer(peer:String,signal:CallSignal):Boolean = withContext(Dispatchers.Main.immediate) {
        if(!BackgroundConnection.visible || !enabled(peer) || repo.state.value.peers.none { it.id==peer } || signal.kind!=CallSignalKind.OFFER ||
            !validCallSignal(signal)) return@withContext false
        sessions[peer]?.sendCallOffer(signal)==true
    }

    suspend fun tick(uploaded:Set<String>,allowGroupTraffic:Boolean=true,canDispatchQueued:(Peer)->Boolean={ true })=withContext(Dispatchers.Main.immediate) {
        val state=repo.state.value
        val now=elapsedNow()
        val backgroundExpired=backgroundSince?.let { now-it>=BACKGROUND_GRACE }==true
        attempts.entries.removeAll { (peer,last) -> peer!=focus && now-last>=IDLE_PROBE_INTERVAL }
        probeFailures.keys.retainAll(attempts.keys)
        recoveryPeers.entries.removeAll { it.value<=now || !configured(it.key) }
        successfulConnections.entries.removeAll { now-it.value>=15*60_000L }
        val probes=pendingProbes.value
        val expiredProbes=probes.filterValues { !it.valid() }.keys
        if(expiredProbes.isNotEmpty()) {
            pendingProbes.value=probes-expiredProbes
            expiredProbes.forEach(::deferProbe)
        }
        answeredProbes.entries.removeAll { !it.value.canAcceptOffer() }
        for(session in sessions.values.toList()) {
            session.clearFinished(state.outbox,now)
            session.expireAttachment(now)
            when {
                !configured(session.peer) || backgroundExpired && !session.canStayInBackground() -> session.close()
                !enabled(session.peer) -> session.close(reconnect=true)
                session.disconnectedAt?.let { now-it>=ICE_DISCONNECT_GRACE }==true -> session.close(reconnect=true)
                (if(session.open) session.idleExpired(now) else now-session.activityAt>DIRECT_CONNECT_TIMEOUT) -> {
                    if(!session.open) Diagnostics.info { "direct messages: signaling or ICE timed out" }
                    session.close()
                }
                session.open && (BackgroundConnection.visible || session.canStayInBackground()) -> session.keepAlive(now)
            }
        }
        if(!state.internetMessages) return@withContext
        if(BackgroundConnection.visible) probeFocusedChat()
        if(BackgroundConnection.visible && localReadiness()==true && now>=nextRecoveryAt) {
            val candidates=recoveryPeers.keys
            val peer=focus?.takeIf { it in candidates && canProbe(it,now) }
                ?: candidates.lastOrNull { canProbe(it,now) }
            if(peer!=null) {
                nextRecoveryAt=now+RECOVERY_RETRY_INTERVAL
                offer(peer)
            }
        }
        diskFallback.entries.removeAll { it.key !in state.outbox || it.value<=now }
        if(state.outbox.isEmpty()) return@withContext
        val directSessions=sessions.values.filter { session ->
            session.open && (BackgroundConnection.visible || session.canStayInBackground()) && transportPeer(session.peer)?.let(canDispatchQueued)==true
        }.associateBy { it.peer }
        if(!BackgroundConnection.visible && directSessions.isEmpty()) return@withContext
        val queue=if(directSessions.isEmpty()) state.outbox.takeLast(64).asReversed() else state.outbox
        val events=queue.asSequence().mapNotNull(state.events::eventById)
            .filter { it.id !in state.delivered && it.canUseInternetMessages() }
        var groupProbe:String?=null
        for(event in events) {
            if(event.kind==Kind.GROUP && (!allowGroupTraffic || !canUseGroupRoute(state,event))) continue
            val session=directSessions[event.chatId]
            if(session!=null) {
                session.sendEvent(event)
            } else if(BackgroundConnection.visible && event.id !in uploaded && groupProbe==null && !app.submarine.BuildConfig.GROUP_BOT && sessions.size<2 &&
                (focus==null || focus==event.chatId) && event.isGroupWire("meshLine") &&
                groupDirectAttemptIsFresh(event,System.currentTimeMillis()) && canProbe(event.chatId,now)) groupProbe=event.chatId
        }
        if(groupProbe!=null && now>=nextRecoveryAt) {
            nextRecoveryAt=now+RECOVERY_RETRY_INTERVAL
            offer(groupProbe)
        }
    }

    fun stop(preserveRecovery:Boolean=false,preserveResume:Boolean=false)=scope.launch {
        // The foreground transport also stops entirely when background reception is disabled.
        resumePeer=if(preserveResume) focus?.takeIf { sessions[it]?.open==true } ?: resumePeer else null
        sessions.values.toList().forEach { it.close() }
        if(!preserveRecovery && !preserveResume) { attempts.clear(); probeFailures.clear() }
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

    private fun transportPeer(peer:String):Peer? {
        val state=repo.state.value
        return state.peers.firstOrNull { it.id==peer && it.hasGroupDiskKeys() }
            ?: state.groupDirectPeer(repo.identity.id,peer)
    }

    private fun canUseGroupRoute(state:VaultState,event:Event)=event.isDirectGroupTraffic() &&
        (state.peers.any { it.id==event.chatId } || state.allowsScopedGroupEvent(repo.identity.id,event.chatId,event))

    private fun configured(peer:String):Boolean {
        val state=repo.state.value
        return state.internetMessages && state.diskUrl.isNotEmpty() && transportPeer(peer)!=null
    }
    private fun enabled(peer:String)=localReadiness()==true && configured(peer)

    private fun canStart(peer:String)=enabled(peer) && BackgroundConnection.visible && peer !in sessions && sessions.size<2
    private fun canProbe(peer:String,now:Long):Boolean {
        val active=(recoveryPeers[peer] ?: 0L)>now
        return canStart(peer) && allowProbe(peer) && pendingProbes.value[peer]?.valid()!=true &&
            answeredProbes[peer]?.canAcceptOffer()!=true &&
            directProbeDue(attempts[peer],now,active,active && peer==focus,probeFailures[peer] ?: 0)
    }

    private fun deferProbe(peer:String) {
        val now=elapsedNow()
        attempts[peer]=now
        val failures=((probeFailures[peer] ?: 0)+1).coerceAtMost(MAX_FAST_PROBE_RETRIES+1)
        probeFailures[peer]=failures
        val active=(recoveryPeers[peer] ?: 0L)>now
        Diagnostics.info { "direct messages: probe failed ($failures), retry in ${directProbeInterval(active,active && peer==focus,failures)}ms" }
    }

    private fun observeFocusedMessage(peer:String) {
        val events=repo.state.value.events
        val latest=if(events is EventLog) events.maximum(peer) else events.asSequence()
            .filter { it.chatId==peer && it.kind==Kind.MESSAGE }.maxOfOrNull { it.timestamp } ?: 0L
        val marker=peer to latest
        if(lastFocusedMessage==marker) return
        lastFocusedMessage=marker
        if(System.currentTimeMillis()-latest in -60_000L..FOCUSED_RECOVERY_WINDOW)
            rememberRecoveryPeer(peer,latest,FOCUSED_RECOVERY_WINDOW)
    }

    private fun probeFocusedChat() {
        val peer=focus ?: return
        observeFocusedMessage(peer)
        val active=(recoveryPeers[peer] ?: 0L)>elapsedNow()
        if(!active && !reconnectFocused && peer !in attempts && !probeAlternative(peer) &&
            (!focusProbePending || !repo.state.value.directProbeOnOpen)) return
        if(peer in sessions || pendingProbes.value[peer]?.valid()==true) {
            focusProbePending=false
            reconnectFocused=false
        } else if(canProbe(peer,elapsedNow())) {
            offer(peer)
            focusProbePending=false
            reconnectFocused=false
        }
    }

    private fun rememberRecoveryPeer(peer:String,timestamp:Long,window:Long=if(peer==focus) FOCUSED_RECOVERY_WINDOW else SIGNAL_LIFETIME) {
        val remaining=(window-(System.currentTimeMillis()-timestamp)).coerceIn(0L,window)
        val previous=recoveryPeers.remove(peer) ?: 0L
        recoveryPeers[peer]=maxOf(previous,elapsedNow()+remaining)
        if(recoveryPeers.size>6) {
            val oldest=recoveryPeers.keys.first()
            recoveryPeers.remove(oldest)
        }
    }

    private fun offer(peer:String) {
        val now=elapsedNow()
        if(!canProbe(peer,now)) return
        if(attempts[peer]?.let { now-it>=ACTIVE_PROBE_INTERVAL }!=false) probeFailures.remove(peer)
        attempts[peer]=now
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
        private var keepAliveAt=0L
        private var remoteChatOpen=false
        private var remoteIdlePolicy:ChatIdlePolicy?=null
        private var announcedIdlePolicy:ChatIdlePolicy?=null
        private val chatIdle=ChatIdleWindow(elapsedNow())
        private var usesRelay:Boolean=false
        private var routeConfirmed=false
        private var routeStatsAt=0L
        private var lastRouteDetails:InternetLinkDetails?=null
        private var remoteAttachments=false
        private var attachmentStream:DirectAttachmentStream?=null
        private var attachmentReceiveJob:Job?=null
        private var attachmentReceipt:Pair<String,CompletableDeferred<Boolean>>?=null
        private var attachmentReady:CompletableDeferred<Boolean>?=null
        private val waitingDiskReceipts=mutableMapOf<String,CompletableDeferred<Boolean>>()
        private val waiting=linkedMapOf<String,Long>()
        private val sentReceipts=DirectReceiptWindow()
        private val waitingCalls=linkedMapOf<String,CompletableDeferred<Boolean>>()
        private val connection=checkNotNull(factory.createPeerConnection(
            PeerConnection.RTCConfiguration(servers.ordered().map {
                PeerConnection.IceServer.builder(it).createIceServer()
            }).apply { sdpSemantics=PeerConnection.SdpSemantics.UNIFIED_PLAN },
            object:PeerConnection.Observer {
                override fun onIceGatheringChange(state:PeerConnection.IceGatheringState) {
                    if(state==PeerConnection.IceGatheringState.COMPLETE) post { publish() }
                }
                override fun onIceConnectionChange(state:PeerConnection.IceConnectionState) {
                    Diagnostics.info { "direct messages: ICE $state" }
                    post {
                        when(state) {
                            PeerConnection.IceConnectionState.DISCONNECTED -> {
                                if(disconnectedAt==null) {
                                    disconnectedAt=elapsedNow()
                                    if(open) reportRoute(peer,(lastRouteDetails ?: InternetLinkDetails(null,null,null)).copy(usable=false))
                                }
                            }
                            PeerConnection.IceConnectionState.CONNECTED,PeerConnection.IceConnectionState.COMPLETED -> {
                                val recovering=disconnectedAt!=null
                                disconnectedAt=null
                                if(recovering && open) reportSelectedRoute()
                            }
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
                keepAliveAt=activityAt
                chatIdle.activity(activityAt)
                announceFocus(activityAt)
                attempts.remove(peer)
                probeFailures.remove(peer)
                successfulConnections[peer]=activityAt
                // A newly established channel can retry a prior failed delivery immediately.
                diskFallback.keys.removeAll { repo.state.value.events.eventById(it)?.chatId==peer }
                send(InternetFrame(id,attachmentCapability=true))
                Diagnostics.info { "direct messages: data channel opened" }
                online(peer,false)
                reportSelectedRoute()
                if(focus==peer && typingUntil>activityAt && repo.state.value.sendTypingStatus) sendTyping(true)
            } else if(live) close()
        },received={ payload -> scope.launch { receive(payload) } })

        private fun post(action:()->Unit) { scope.launch { if(live) action() } }

        fun reportSelectedRoute() {
            if(!live || !open || disconnectedAt!=null) return
            routeStatsAt=elapsedNow()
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
                    if(disconnectedAt!=null) return@post
                    val details=InternetLinkDetails(protocol,relayed,rtt)
                    if(lastRouteDetails?.protocol!=details.protocol || lastRouteDetails?.relayed!=details.relayed)
                        Diagnostics.info { "direct messages: selected route local=$localType remote=$remoteType" }
                    if(relayed!=null) { usesRelay=relayed;routeConfirmed=true }
                    lastRouteDetails=details
                    reportRoute(peer,details)
                }
            }
        }

        fun describe() {
            if(!enabled(peer)) { close(); return }
            val observer=observer(created={ sdp ->
                connection.setLocalDescription(observer(set={
                    localSet=true
                    if(connection.iceGatheringState()==PeerConnection.IceGatheringState.COMPLETE) publish()
                    else scope.launch {
                        delay(7_000)
                        if(live) publish(allowHostOnly=false)
                        delay(5_000)
                        if(live) publish()
                    }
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

        private fun publish(allowHostOnly:Boolean=true) {
            if(!enabled(peer)) { close(); return }
            if(!localSet || announced) return
            val sdp=connection.localDescription?.description ?: return
            val candidates=sdp.lineSequence().filter { it.startsWith("a=candidate:") }.toList()
            // The Disk signaling sends one SDP, so a late STUN candidate cannot be added to it.
            if(!allowHostOnly && candidates.none { " typ srflx " in it || " typ relay " in it }) return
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
            if(!open || disconnectedAt!=null) return false
            val state=repo.state.value
            if(event.id in state.delivered) return true
            if(event.id !in state.outbox || event.id in diskFallback || event.kind==Kind.GROUP &&
                (usesRelay || !canUseGroupRoute(state,event))) return false
            val now=elapsedNow()
            waiting[event.id]?.let { sentAt ->
                if(now-sentAt<3_000) return true
                waiting.remove(event.id)
                claims.release(event.id,DirectRoute.WEBRTC)
                sending.value=sending.value-event.id
                diskFallback[event.id]=now+15_000
                reportDeliveryFailure(peer)
                return false
            }
            if(waiting.size>=8) return false
            if(!claims.acquire(peer,event.id,DirectRoute.WEBRTC)) return true
            if(!send(InternetFrame(id,event=event))) {
                claims.release(event.id,DirectRoute.WEBRTC)
                reportDeliveryFailure(peer)
                return false
            }
            waiting[event.id]=now
            sentReceipts.record(event.id,now)
            sending.value=sending.value+event.id
            activityAt=now
            chatIdle.activity(now)
            return true
        }

        fun clearFinished(outbox:Collection<String>,now:Long) {
            sentReceipts.expire(now)
            val finished=waiting.filter { (id,sentAt) -> id !in outbox || now-sentAt>=3_000 }.keys
            if(finished.isEmpty()) return
            var timedOut=false
            for(id in finished) {
                waiting.remove(id)
                claims.release(id,DirectRoute.WEBRTC)
                if(id in outbox) {
                    diskFallback[id]=now+15_000
                    timedOut=true
                }
            }
            if(timedOut) reportDeliveryFailure(peer)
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
                if(active) chatIdle.activity(now)
            }
        }

        fun canStayInBackground()=open && !usesRelay && retainBackgroundLink()

        private fun localChatOpen()=BackgroundConnection.visible && focus==peer

        fun idleExpired(now:Long)=chatIdle.expired(now,localChatOpen(),remoteChatOpen,repo.state.value.chatIdlePolicy,remoteIdlePolicy)

        fun announceFocus(now:Long) {
            idleExpired(now)
            if(!open || disconnectedAt!=null) return
            val policy=repo.state.value.chatIdlePolicy.normalized()
            if(policy!=announcedIdlePolicy && send(InternetFrame(id,chatIdlePolicy=policy))) announcedIdlePolicy=policy
            if(send(InternetFrame(id,chatOpen=localChatOpen()))) keepAliveAt=now
        }

        fun keepAlive(now:Long) {
            val interval=if(localChatOpen() || remoteChatOpen) 10_000L else DIRECT_KEEPALIVE
            if(now-keepAliveAt>=interval || announcedIdlePolicy!=repo.state.value.chatIdlePolicy.normalized()) announceFocus(now)
            val statsInterval=if(!routeConfirmed) 2_000L else interval
            if(now-routeStatsAt>=statsInterval) reportSelectedRoute()
        }

        suspend fun sendCallOffer(signal:CallSignal):Boolean {
            if(!live || !open || waitingCalls.size>=4 || signal.id in waitingCalls) return false
            val receipt=CompletableDeferred<Boolean>()
            waitingCalls[signal.id]=receipt
            return try {
                if(!send(InternetFrame(id,call=signal,callData=signal.sharedInvite?.wireData()))) false
                else {
                    activityAt=elapsedNow()
                    chatIdle.activity(activityAt)
                    withTimeoutOrNull(1_500L) { receipt.await() }==true
                }
            } finally { waitingCalls.remove(signal.id) }
        }

        suspend fun sendDiskReceipts(ids:List<String>):Boolean {
            if(!live || !open || usesRelay || !remoteAttachments || ids.isEmpty() || ids.size>48 || waitingDiskReceipts.size>=2) return false
            val nonce=newId()
            val result=CompletableDeferred<Boolean>()
            waitingDiskReceipts[nonce]=result
            return try {
                send(InternetFrame(id,diskReceipts=DirectDiskReceipts(nonce,ids))) &&
                    withTimeoutOrNull(1_500L) { result.await() }==true
            } finally { waitingDiskReceipts.remove(nonce) }
        }

        fun canTransferAttachments()=live && open && disconnectedAt==null && routeConfirmed && !usesRelay && remoteAttachments

        suspend fun sendAttachment(event:Event,sealed:ByteArray):Boolean {
            if(!canTransferAttachments() || sealed.size !in 1..MAX_ENVELOPE || attachmentReceipt!=null) return false
            val receipt=CompletableDeferred<Boolean>()
            attachmentReceipt=event.id to receipt
            val ready=CompletableDeferred<Boolean>()
            attachmentReady=ready
            sentReceipts.record(event.id,elapsedNow())
            sending.value=sending.value+event.id
            try {
                return withTimeoutOrNull(ATTACHMENT_STREAM_TIMEOUT+35_000L) {
                    if(!send(InternetFrame(id,attachmentStart=DirectAttachmentStart(event.id,sealed.size,event.albumId.isNotEmpty())))) return@withTimeoutOrNull false
                    if(withTimeoutOrNull(35_000L) { ready.await() }!=true) return@withTimeoutOrNull false
                    var offset=0
                    while(offset<sealed.size) {
                        if(!canTransferAttachments() || event.id !in repo.state.value.outbox) return@withTimeoutOrNull false
                        while(control.bufferedAmount>128*1024L && canTransferAttachments()) delay(12)
                        if(!canTransferAttachments()) return@withTimeoutOrNull false
                        val count=minOf(ATTACHMENT_CHUNK_BYTES,sealed.size-offset)
                        val part=Base64.encodeToString(sealed,offset,count,Base64.NO_WRAP)
                        val frame=JSONObject().put("attachment",event.id).put("session",id).put("offset",offset).put("part",part)
                        if(!control.send(frame)) return@withTimeoutOrNull false
                        offset+=count
                        activityAt=elapsedNow();chatIdle.activity(activityAt)
                        yield()
                    }
                    receipt.await()
                }==true
            } finally {
                attachmentReceipt=null
                attachmentReady=null
                sending.value=sending.value-event.id
            }
        }

        private fun discardAttachmentStream() {
            if(attachmentStream==null) return
            attachmentStream=null
            attachmentReceiving.release()
        }
        fun expireAttachment(now:Long) {
            if(attachmentStream?.let { now-it.started>=ATTACHMENT_STREAM_TIMEOUT }==true) discardAttachmentStream()
        }
        private suspend fun receiveAttachmentPart(payload:JSONObject,recipient:Peer) {
            val stream=attachmentStream ?: return
            if(payload.optString("session")!=id || payload.optString("attachment")!=stream.event) return
            val text=payload.optString("part")
            if(payload.optInt("offset",-1)!=stream.received || text.length !in 1..(ATTACHMENT_CHUNK_BYTES*4/3+8)) {
                discardAttachmentStream();return
            }
            val part=runCatching { Base64.decode(text,Base64.NO_WRAP) }.getOrNull()
            if(part==null) { discardAttachmentStream();return }
            if(part.size !in 1..ATTACHMENT_CHUNK_BYTES || part.size>stream.bytes.size-stream.received) { discardAttachmentStream();return }
            part.copyInto(stream.bytes,stream.received)
            stream.received+=part.size
            activityAt=elapsedNow();chatIdle.activity(activityAt)
            if(stream.received!=stream.bytes.size) return
            attachmentStream=null
            try {
                val packet=withContext(Dispatchers.IO) { codec.decodeFromString<Packet>(repo.cloudCrypto.decrypt(recipient,stream.bytes).decodeToString()) }
                val event=packet.event?.takeIf { it.id==stream.event && it.origin==peer && it.attachment!=null && it.kind in setOf(Kind.MESSAGE,Kind.EDIT) } ?: return
                if(event.kind==Kind.MESSAGE) repo.expectIncomingAttachment(peer,event.id,text=event.text,album=event.albumId.isNotEmpty())
                else repo.dismissIncomingAttachment(peer,event.id)
                if(!live || !enabled(peer) || repo.state.value.peers.none { it.id==peer }) return
                val ack=repo.receive(peer,packet).acknowledgment
                if(live && ack==event.id) send(InternetFrame(id,receipt=ack))
            } finally { attachmentReceiving.release() }
        }

        fun sendGroupDiskReady(group:String):Boolean = live && open && !usesRelay &&
            send(InternetFrame(id,groupDiskReady=group))

        private fun send(frame:InternetFrame):Boolean {
            if(!enabled(peer)) return false
            val state=repo.state.value
            if(state.peers.none { it.id==peer } && (frame.call!=null || frame.typing!=null ||
                    frame.event?.let { !canUseGroupRoute(state,it) }==true)) return false
            val recipient=transportPeer(peer) ?: return false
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
                val recipient=transportPeer(peer) ?: return
                val personal=repo.state.value.peers.any { it.id==peer }
                if(payload.has("attachment")) {
                    if(personal) receiveAttachmentPart(payload,recipient)
                    return
                }
                val content=payload.optString("sealed")
                if(content.length !in 1..48_000) return
                val frame=codec.decodeFromString<InternetFrame>(repo.cloudCrypto.decrypt(
                    recipient,Base64.decode(content,Base64.NO_WRAP)).decodeToString())
                if(frame.session!=id || !live) return
                activityAt=elapsedNow()
                if(frame.attachmentCapability==true) remoteAttachments=true
                frame.attachmentStart?.let { start ->
                    if(personal && !usesRelay && validId(start.event) && start.size in 1..MAX_ENVELOPE &&
                        attachmentStream==null && attachmentReceiveJob==null) {
                        repo.expectIncomingAttachment(peer,start.event,album=start.album)
                        val worker=scope.launch(start=CoroutineStart.LAZY) {
                            var acquired=false
                            var streamOwnsPermit=false
                            try {
                                val ready=withTimeoutOrNull(30_000L) { attachmentReceiving.acquire();acquired=true;true }==true
                                if(!ready || !live || !open || usesRelay || attachmentStream!=null) return@launch
                                attachmentStream=DirectAttachmentStream(start.event,ByteArray(start.size),elapsedNow())
                                streamOwnsPermit=true
                                if(!send(InternetFrame(id,attachmentReady=start.event))) discardAttachmentStream()
                            } finally {
                                if(acquired && !streamOwnsPermit) attachmentReceiving.release()
                                attachmentReceiveJob=null
                            }
                        }
                        attachmentReceiveJob=worker
                        worker.start()
                    }
                }
                frame.attachmentReady?.takeIf { it==attachmentReceipt?.first }?.let { attachmentReady?.complete(true) }
                frame.diskReceipts?.takeIf { validId(it.nonce) }?.let { receipt ->
                    if(repo.acknowledgeDiskReceipts(peer,receipt.events)) send(InternetFrame(id,diskReceiptsConfirmed=receipt.nonce))
                }
                frame.diskReceiptsConfirmed?.let { waitingDiskReceipts[it]?.complete(true) }
                frame.groupDiskReady?.let { group ->
                    if(repo.state.value.canNotifyGroupDisk(repo.identity.id,peer,group)) onGroupDiskReady(peer)
                }
                frame.chatIdlePolicy?.let { remoteIdlePolicy=it.normalized() }
                frame.chatOpen?.let {
                    remoteChatOpen=it
                    idleExpired(activityAt)
                }
                if(frame.event!=null || frame.call!=null || frame.typing==true) chatIdle.activity(activityAt)
                frame.typing?.takeIf { personal }?.let {
                    Diagnostics.info { "direct messages: typing ${if(it) "started" else "stopped"}" }
                    online(peer,it)
                }
                frame.call?.takeIf { personal && it.kind==CallSignalKind.OFFER }?.let { offer ->
                    val decoded=Packet(name=recipient.name,status=recipient.status,call=offer,data=frame.callData).callWithInvitation()
                    if(decoded!=null && validCallSignal(decoded)) {
                        callOffer(peer,decoded)?.let { accepted -> send(InternetFrame(id,callReceipt=accepted)) }
                    }
                }
                frame.callReceipt?.let { waitingCalls[it]?.complete(true) }
                frame.event?.takeIf { it.canUseInternetMessages() && it.origin==peer && (personal || it.isDirectGroupTraffic()) }?.let { event ->
                    val receipt=repo.receive(peer,Packet(name=recipient.name,status=recipient.status,event=event)).acknowledgment
                    if(live && receipt!=null) send(InternetFrame(id,receipt=receipt))
                }
                frame.receipt?.takeIf { sentReceipts.accepts(it,elapsedNow()) }?.let { receipt ->
                    repo.state.value.events.find { it.id==receipt && it.chatId==peer && it.origin==repo.identity.id &&
                        it.id in repo.state.value.outbox }?.let {
                        repo.acknowledge(it,if(usesRelay) MessageRoute.WEBRTC_RELAY else MessageRoute.WEBRTC)
                    }
                    attachmentReceipt?.takeIf { it.first==receipt }?.second?.complete(true)
                    sentReceipts.remove(receipt)
                    waiting.remove(receipt)
                    claims.release(receipt,DirectRoute.WEBRTC)
                    diskFallback.remove(receipt)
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
            waitingDiskReceipts.values.forEach { it.complete(false) }
            attachmentReceipt?.second?.complete(false)
            attachmentReady?.complete(false)
            attachmentReceiveJob?.cancel()
            attachmentReceiveJob=null
            discardAttachmentStream()
            if(sessions[peer]===this) {
                sessions.remove(peer)
                online(peer,null)
                val now=elapsedNow()
                if(reconnect && open && configured(peer)) {
                    attempts[peer]=now-10_000L
                    if(peer==focus) { reconnectFocused=true; attempts.remove(peer); probeFailures.remove(peer) }
                } else if(!open && attempts.containsKey(peer) && BackgroundConnection.visible && enabled(peer)) {
                    deferProbe(peer)
                }
            }
            waiting.keys.forEach { diskFallback[it]=elapsedNow()+15_000 }
            sending.value=sending.value-waiting.keys
            waiting.keys.forEach { claims.release(it,DirectRoute.WEBRTC) }
            waiting.clear()
            control.close()
            connection.close()
            connection.dispose()
        }
    }
}
