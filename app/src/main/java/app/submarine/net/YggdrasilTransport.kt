package app.submarine.net

import android.os.SystemClock
import android.util.Base64
import app.submarine.core.Kind
import app.submarine.core.MAX_ATTACHMENT
import app.submarine.core.MAX_ENVELOPE
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import app.submarine.BackgroundConnection
import app.submarine.core.ChatIdlePolicy
import app.submarine.core.CallSignal
import app.submarine.core.callWithInvitation
import app.submarine.core.DEFAULT_PORT
import app.submarine.core.DirectMessagePriority
import app.submarine.core.Event
import app.submarine.core.EventLog
import app.submarine.core.MessageRoute
import app.submarine.core.Packet
import app.submarine.core.Peer
import app.submarine.core.codec
import app.submarine.core.eventById
import app.submarine.core.groupDirectPeer
import app.submarine.core.allowsScopedGroupEvent
import app.submarine.core.groupDiskPeer
import app.submarine.core.VaultState
import app.submarine.core.publishedStatus
import app.submarine.core.validCallSignal
import app.submarine.core.wireData
import app.submarine.data.Repository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

internal const val YGG_CAPABILITY_FILE="capabilities-yggdrasil.bin"
internal const val YGG_ATTACHMENT_CAPABILITY="attachments-v1"
private const val YGG_DISK_RECEIPTS_PREFIX="disk-receipts:"
internal const val YGG_CAPABILITY_INTERVAL=5*60_000L
private const val YGG_ADDRESS_TTL=15*60_000L
private const val YGG_RTC_CONTROL_PREFIX="rtc-control-v1:"
private const val YGG_PORT=DEFAULT_PORT+1
private const val MAX_YGG_PACKET=65_536
private const val YGG_FOCUS_INTERVAL=30_000L
private const val YGG_OPEN_CHAT_PROBE_INTERVAL=10_000L
private const val YGG_OPEN_CHAT_ROUTE_TIMEOUT=25_000L
private const val YGG_FOCUSED_RECOVERY_WINDOW=120_000L
private const val YGG_FOCUS_TIMEOUT=75_000
private const val YGG_FOCUS_ONLY=2
private const val YGG_SHARED_IDLE_POLICY=3
private const val YGG_FOCUS_ENDPOINT=0x80
private const val YGG_CACHED_CONNECTIONS=4
private val LOOPBACK=InetAddress.getByAddress(byteArrayOf(127,0,0,1))
private val NODE_KEY=Regex("[0-9a-f]{64}")
internal fun isYggNode(value:String):Boolean=value.startsWith("key:") && NODE_KEY.matches(value.removePrefix("key:"))

internal fun parseYggdrasilAddress(value:String):Inet6Address? {
    if(value.length !in 2..39 || ':' !in value || value.any { it !in "0123456789abcdefABCDEF:" }) return null
    return runCatching { InetAddress.getByName(value) as? Inet6Address }.getOrNull()
        ?.takeIf { it.address[0].toInt() in 2..3 }
}

/** Authenticated Submarine packets carried by the embedded node or a routed Yggdrasil interface. */
internal class YggdrasilTransport(
    private val repo:Repository,
    private val bootstrapPeers:String?=null,
    private val acceptCall:(String,CallSignal)->String?={ _,_ -> null },
    private val onGroupDiskReady:(String)->Unit={},
    private val claims:DirectMessageClaims=DirectMessageClaims(),
    private val acceptRtcControl:suspend (String,YggRtcControl)->Boolean={ _,_ -> false },
    private val directAvailable:()->Boolean={ !BackgroundConnection.directRestrictedNow() }
) {
    internal data class ActivePeer(val since:Long,val latest:Long,val typingUntil:Long=0,val quality:DirectRouteQuality?=null)
    private val active=MutableStateFlow<Map<String,ActivePeer>>(emptyMap())
    val activePeers=active.asStateFlow()
    internal val connectingPeers=MutableStateFlow<Set<String>>(emptySet())

    private data class Endpoint(val destination:String,val expiresAt:Long,val attachments:Boolean)
    private data class Proxy(val port:Int,val gate:ByteArray)
    private data class LocalRoute(val destination:String,val address:Inet6Address?=null,val proxy:Proxy?=null)
    private class OpenSocket(val socket:SSLSocket,val peer:String,val destination:String,val route:LocalRoute,now:Long) {
        val idle=ChatIdleWindow(now)
        var remoteOpen=false
        var remotePolicy:ChatIdlePolicy?=null
        var sharesPolicy=false
        var endpointSupported:Boolean?=null
        var remoteTyping=false
        @Volatile var probeAt=now
        var lastDeliveryAt=now
    }
    private val peers=ConcurrentHashMap<String,Endpoint>()
    private val nextDial=ConcurrentHashMap<String,Long>()
    private val dialFailures=ConcurrentHashMap<String,Int>()
    private val alternativeProbeAt=ConcurrentHashMap<String,Long>()
    private val sending=ConcurrentHashMap.newKeySet<String>()
    private val receiving=Semaphore(8)
    private val receivingAttachment=Semaphore(1)
    private val sendingAttachment=Semaphore(1)
    private val attachmentTransfers=MutableStateFlow<Set<String>>(emptySet())
    internal val attachmentsInTransit=attachmentTransfers.asStateFlow()
    private val flushedAttachments=MutableStateFlow<Set<String>>(emptySet())
    internal val attachmentsSent=flushedAttachments.asStateFlow()
    private val inbound=ConcurrentHashMap.newKeySet<SSLSocket>()
    private val recentSockets=ConcurrentHashMap<String,OpenSocket>()
    private val socketLocks=Array(32) { Mutex() }
    private fun socketLock(peer:String)=socketLocks[peer.hashCode() and (socketLocks.size-1)]
    @Volatile private var draft:Pair<String,Long>?=null
    @Volatile private var local:LocalRoute?=null
    @Volatile private var focusedPeer:String?=null

    fun focus(peer:String?) {
        val previous=focusedPeer
        if(previous==peer) return
        focusedPeer=peer
        previous?.let { recentSockets[it]?.probeAt=0; alternativeProbeAt.remove(it) }
        peer?.let { recentSockets[it]?.probeAt=0; nextDial.remove(it); dialFailures.remove(it); alternativeProbeAt.remove(it) }
    }

    fun noteTyping(peer:String,active:Boolean) {
        if(active && focusedPeer==peer) draft=peer to (SystemClock.elapsedRealtime()+4_000L)
        else if(draft?.first==peer) draft=null
    }

    private fun typingFor(peer:String,now:Long):Boolean =
        focusedPeer==peer && repo.state.value.sendTypingStatus &&
            draft?.let { it.first==peer && now<it.second }==true

    private fun routeTimeout(peer:String)=if(focusedPeer==peer) YGG_OPEN_CHAT_ROUTE_TIMEOUT else YGG_FOCUS_TIMEOUT.toLong()
    private fun probeInterval(peer:String,remoteOpen:Boolean)=if(focusedPeer==peer || remoteOpen) YGG_OPEN_CHAT_PROBE_INTERVAL else YGG_FOCUS_INTERVAL

    private fun invalidatePeerRoute(peer:String,attemptStartedAt:Long) {
        // A concurrent successful inbound exchange is newer evidence than this failed attempt.
        active.update { peers -> if(peers[peer]?.latest?.let { it<=attemptStartedAt }==true) peers-peer else peers }
    }

    // Incoming probes prove reachability but cannot carry outgoing messages.
    @Volatile private var lastFocusedExchange:Pair<String,Long>?=null

    private fun verifiedPeer(peer:String,now:Long,typing:Boolean?=null,rttMs:Int?=null) {
        if(!enabled()) return
        // Keep-alive probes alone must not restart a deliberately idle session.
        if(focusedPeer==peer && typing!=false) lastFocusedExchange=peer to now
        nextDial.remove(peer)
        dialFailures.remove(peer)
        active.update { peers ->
            val previous=peers[peer]?.takeIf { now-it.latest<routeTimeout(peer) }
            val since=previous?.since ?: now
            val quality=rttMs?.let { DirectRouteQuality.sample(previous?.quality,it,now) } ?: previous?.quality
            val typingUntil=when(typing) {
                true -> now+DIRECT_TYPING_TTL_MS
                false -> 0L
                null -> peers[peer]?.typingUntil ?: 0L
            }
            peers+(peer to ActivePeer(since,now,typingUntil,quality))
        }
    }

    private fun deferRouteRetry(peer:String,startedAt:Long,waitForRoute:Boolean) {
        if(active.value[peer]?.latest?.let { it>startedAt }==true) return
        val attempt=dialFailures.merge(peer,1) { count,_ -> (count+1).coerceAtMost(5) } ?: 1
        val hadActiveRoute=hasActiveRoute(peer)
        invalidatePeerRoute(peer,startedAt)
        val retryDelay=when {
            hadActiveRoute -> 2_000L
            focusedPeer==peer || waitForRoute -> (2_000L shl (attempt-1)).coerceAtMost(30_000L)
            else -> 60_000L
        }
        nextDial[peer]=SystemClock.elapsedRealtime()+retryDelay
        android.util.Log.d("SubmarineYgg","Direct route attempt $attempt failed; retry in ${retryDelay}ms")
    }

    private fun recentFocusedChatActivity(state:VaultState,peer:String,now:Long):Boolean {
        if(focusedPeer!=peer || !BackgroundConnection.visible) return false
        lastFocusedExchange?.let { (id,at) ->
            if(id==peer && SystemClock.elapsedRealtime()-at in 0..YGG_FOCUSED_RECOVERY_WINDOW) return true
        }
        val events=state.events
        val latest=if(events is EventLog) events.maximum(peer) else events.asSequence()
            .filter { it.chatId==peer && it.kind==Kind.MESSAGE }.maxOfOrNull { it.timestamp } ?: 0L
        return now-latest in -60_000L..YGG_FOCUSED_RECOVERY_WINDOW
    }
    private fun enabled()=repo.state.value.yggdrasilEnabled && directAvailable()

    fun localAddress():String?=local?.takeIf { enabled() && (it.proxy==null || EmbeddedYggdrasil.connected()) }?.destination

    private fun destination(peer:Peer,now:Long)=peers[peer.id]?.takeIf { it.expiresAt>now }?.destination
        ?: peer.yggdrasilKey.takeIf(::isYggNode)

    fun supportsCalls(peer:Peer):Boolean = EmbeddedYggdrasil.available && enabled() &&
        peer.encryptionKey.isNotEmpty() && destination(peer,SystemClock.elapsedRealtime())?.let(::isYggNode)==true

    suspend fun sendCall(peer:Peer,signal:CallSignal,waitForRoute:Boolean,maySend:()->Boolean={ true }):Boolean {
        val source=local?.takeIf { it.proxy!=null } ?: return false
        if(!supportsCalls(peer) || !EmbeddedYggdrasil.connected() || !validCallSignal(signal)) return false
        val target=destination(peer,SystemClock.elapsedRealtime()) ?: return false
        return try {
            val state=repo.state.value
            val packet=Packet(name=state.name,status=state.publishedStatus(),call=signal,data=signal.sharedInvite?.wireData())
            val sealed=repo.cloudCrypto.encrypt(peer,codec.encodeToString(Packet.serializer(),packet).encodeToByteArray())
            sealed.size<=MAX_YGG_PACKET && transmit(peer,source,target,waitForRoute,sealed,signal.id,maySend,priority=true)
        } catch(e:CancellationException) { throw e }
        catch(e:Exception) {
            android.util.Log.d("SubmarineYgg","Call signal failed: ${e.javaClass.simpleName}")
            false
        }
    }

    internal fun hasActiveRoute(peer:String):Boolean =
        enabled() && active.value[peer]?.let { SystemClock.elapsedRealtime()-it.latest<routeTimeout(peer) }==true

    private fun transportPeer(state:VaultState,id:String):Peer? =
        state.peers.firstOrNull { it.id==id && it.encryptionKey.isNotEmpty() } ?: state.groupDirectPeer(repo.identity.id,id)

    fun canDispatch(peer:Peer):Boolean {
        val source=local ?: return false
        if(!enabled() || peer.encryptionKey.isEmpty() || source.proxy!=null && !EmbeddedYggdrasil.connected()) return false
        val now=SystemClock.elapsedRealtime()
        val target=destination(peer,now) ?: return false
        return (nextDial[peer.id] ?: 0L)<=now && if(source.proxy!=null) isYggNode(target) else parseYggdrasilAddress(target)!=null
    }

    fun observe(peer:String,advertisement:String,attachments:Boolean=false) {
        val published=advertisement.substringAfter('|',"").toLongOrNull() ?: return
        val age=System.currentTimeMillis()-published
        if(age !in -60_000L until YGG_ADDRESS_TTL) return
        val destination=advertisement.substringBefore('|')
        if(!isYggNode(destination) && parseYggdrasilAddress(destination)==null) return
        val previous=peers.put(peer,Endpoint(destination,SystemClock.elapsedRealtime()+YGG_ADDRESS_TTL-age.coerceAtLeast(0),attachments))
        if(previous?.destination!=destination) { nextDial.remove(peer); dialFailures.remove(peer) }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    suspend fun listen()=coroutineScope {
        while(isActive) {
            val embedded=enabled() && EmbeddedYggdrasil.available
            val address=if(enabled() && !embedded) findLocalAddress() else null
            if(!embedded && address==null) {
                delay(3_000)
                continue
            }
            var usingBridge=false
            val settings=repo.state.value.yggPeerSettings
            try {
                val context=repo.identity.context {
                    val state=repo.state.value
                    val self=repo.identity.id
                    state.peers.mapTo(hashSetOf()) { it.id }.apply {
                        state.groups.forEach { group ->
                            group.transportInvitations.keys.filterTo(this) { group.groupDiskPeer(self,it)!=null }
                        }
                    }
                }
                (context.serverSocketFactory.createServerSocket() as SSLServerSocket).use { server ->
                    server.reuseAddress=true
                    server.enabledProtocols=arrayOf("TLSv1.3")
                    server.needClientAuth=true
                    server.soTimeout=1_000
                    if(embedded) {
                        server.bind(InetSocketAddress(LOOPBACK,0))
                        val seed=repo.yggdrasilSeed()
                        val gate=ByteArray(32).also { SecureRandom().nextBytes(it) }
                        val result=try {
                            EmbeddedYggdrasil.start(seed,server.localPort,bootstrapPeers ?: settings.ordered().joinToString("\n"),gate,
                                repo.previouslySuccessfulYggRoutes().joinToString("\n"))
                        }
                            finally { seed.fill(0) }
                        usingBridge=result!=null
                        val port=result?.substringBefore(':')?.toIntOrNull()?.takeIf { it in 1..65535 }
                        val key=result?.substringAfter(':',"")?.takeIf(NODE_KEY::matches)
                        check(port!=null && key!=null) { "Unable to initialize the embedded Yggdrasil node" }
                        local=LocalRoute("key:$key",proxy=Proxy(port,gate))
                        repo.yggdrasilInvitationHost.value="key:$key"
                    } else {
                        val routed=checkNotNull(address)
                        server.bind(InetSocketAddress(routed,YGG_PORT))
                        local=LocalRoute(routed.hostAddress.substringBefore('%'),address=routed)
                    }
                    var verifyAt=SystemClock.elapsedRealtime()+3_000
                    while(isActive && enabled()) {
                        val currentSettings=repo.state.value.yggPeerSettings
                        if(embedded && bootstrapPeers==null &&
                            (settings.custom!=currentSettings.custom || settings.customFirst!=currentSettings.customFirst)) break
                        val now=SystemClock.elapsedRealtime()
                        if(now>=verifyAt) {
                            active.update { peers -> peers.filter { (peer,verified) -> now-verified.latest<routeTimeout(peer) } }
                            recentSockets.values.forEach {
                                if(it.probeAt<=now && socketLock(it.peer).tryLock()) {
                                    launch(start=kotlinx.coroutines.CoroutineStart.ATOMIC) {
                                        try { if(recentSockets[it.peer]===it && it.probeAt<=now) refreshFocus(it) }
                                        finally { socketLock(it.peer).unlock() }
                                    }
                                }
                            }
                            if(address!=null && address!=findLocalAddress()) break
                            verifyAt=now+3_000
                        }
                        val socket=try { server.accept() as SSLSocket }
                            catch(_:SocketTimeoutException) { continue }
                        if(!receiving.tryAcquire()) socket.close()
                        else {
                            inbound.add(socket)
                            launch(start=kotlinx.coroutines.CoroutineStart.ATOMIC) {
                                try { socket.use { receive(it) } }
                                catch(e:CancellationException) { throw e }
                                catch(e:Exception) {
                                    android.util.Log.d("SubmarineYgg","Receive failed: ${e.javaClass.simpleName}")
                                }
                                finally { inbound.remove(socket); receiving.release() }
                            }
                        }
                    }
                }
            } catch(e:CancellationException) { throw e }
            catch(_:Exception) { delay(3_000) }
            finally {
                local=null
                active.value=emptyMap()
                recentSockets.values.forEach {
                    if(recentSockets.remove(it.peer,it)) runCatching { it.socket.close() }
                }
                inbound.forEach { runCatching { it.close() } }
                repo.yggdrasilInvitationHost.value=null
                if(usingBridge) EmbeddedYggdrasil.stop()
            }
        }
    }

    internal suspend fun sendPendingText(peer:Peer,event:Event):Boolean {
        if(!event.canUseInternetMessages()) return false
        if(event.id in sending) return true
        if(!hasActiveRoute(peer.id)) return false
        // Focused route discovery owns the first outgoing socket. Mailbox work
        // must not contend with its TLS handshake.
        if(focusedPeer==peer.id && recentSockets[peer.id]?.socket?.isClosed!=false) return false
        val state=repo.state.value
        val pending=state.outbox.asSequence().mapNotNull(state.events::eventById)
            .filter { it.chatId==peer.id && it.kind!=Kind.GROUP && it.canUseInternetMessages() && it.id !in state.delivered }
        for(candidate in pending.take(8)) {
            if(!send(peer,candidate)) return false
            if(candidate.id==event.id) return true
        }
        return event.id in repo.state.value.delivered
    }
    suspend fun send(peer:Peer,event:Event,waitForRoute:Boolean=false):Boolean {
        if(!enabled() || !event.canUseInternetMessages()) return false
        val source=local ?: return false
        if(source.proxy!=null && !EmbeddedYggdrasil.connected()) return false
        val now=SystemClock.elapsedRealtime()
        val destination=destination(peer,now) ?: return false
        if((nextDial[peer.id] ?: 0L)>now && !hasActiveRoute(peer.id)) return false
        if(!sending.add(event.id)) return true
        if(!claims.acquire(peer.id,event.id,DirectRoute.YGGDRASIL)) {
            sending.remove(event.id)
            return true
        }
        return try {
            val state=repo.state.value
            if(event.id !in state.outbox || event.id in state.delivered) return true
            val packet=Packet(name=state.name,status=state.publishedStatus(),typing=typingFor(peer.id,now),event=event,yggEndpoint=source.destination)
            val sealed=repo.cloudCrypto.encrypt(peer,codec.encodeToString(Packet.serializer(),packet).encodeToByteArray())
            if(sealed.size>MAX_YGG_PACKET) return false
            connectingPeers.update { it+peer.id }
            val acknowledged=try { transmit(peer,source,destination,waitForRoute,sealed,event.id) }
                finally { connectingPeers.update { it-peer.id } }
            if(!acknowledged) deferRouteRetry(peer.id,now,waitForRoute)
            if(acknowledged) {
                repo.acknowledge(event,MessageRoute.YGGDRASIL)
                if(source.proxy!=null) {
                    try { repo.rememberSuccessfulYggRoute(peer.id,destination) }
                    catch(e:CancellationException) { throw e }
                    catch(_:Exception) { /* Route hints are optional after delivery. */ }
                }
            }
            acknowledged
        } catch(e:CancellationException) { throw e }
        catch(e:Exception) {
            android.util.Log.d("SubmarineYgg","Send failed: ${e.javaClass.simpleName}")
            deferRouteRetry(peer.id,now,waitForRoute)
            false
        } finally {
            claims.release(event.id,DirectRoute.YGGDRASIL)
            sending.remove(event.id)
        }
    }

    internal fun attachmentRouteToken(peer:String):String? {
        if(!hasActiveRoute(peer)) return null
        val endpoint=peers[peer]?.takeIf { it.attachments && it.expiresAt>SystemClock.elapsedRealtime() } ?: return null
        val connected=active.value[peer] ?: return null
        return "${endpoint.destination}:${connected.since}"
    }

    internal suspend fun sendAttachment(peer:Peer,event:Event):DirectAttachmentAttempt = withContext(Dispatchers.IO) {
        val file=event.attachment ?: return@withContext DirectAttachmentAttempt.UNAVAILABLE
        val state=repo.state.value
        if(event.id in state.delivered) return@withContext DirectAttachmentAttempt.DELIVERED
        if(event.kind !in setOf(Kind.MESSAGE,Kind.EDIT) || file.size !in 1..MAX_ATTACHMENT ||
            state.peers.none { it.id==peer.id } || event.chatId!=peer.id || event.id !in state.outbox ||
            !hasActiveRoute(peer.id) || peers[peer.id]?.takeIf { it.expiresAt>SystemClock.elapsedRealtime() }?.attachments!=true)
            return@withContext DirectAttachmentAttempt.UNAVAILABLE
        if(event.id in attachmentTransfers.value) return@withContext DirectAttachmentAttempt.IN_PROGRESS
        if(!sendingAttachment.tryAcquire()) return@withContext DirectAttachmentAttempt.BUSY
        attachmentTransfers.update { it+event.id }
        try {
            val source=local ?: return@withContext DirectAttachmentAttempt.UNAVAILABLE
            val target=destination(peer,SystemClock.elapsedRealtime()) ?: return@withContext DirectAttachmentAttempt.UNAVAILABLE
            val bytes=repo.attachmentBytes(repo.identity.id,file)
            val packet=Packet(name=state.name,status=state.publishedStatus(),event=event,data=Base64.encodeToString(bytes,Base64.NO_WRAP))
            val sealed=repo.cloudCrypto.encrypt(peer,codec.encodeToString(Packet.serializer(),packet).encodeToByteArray())
            val sent=sealed.size<=MAX_ENVELOPE && transmit(peer,source,target,waitForRoute=false,sealed=sealed,id=event.id,
                maySend={ event.id in repo.state.value.outbox },isolated=true,onFlushed={ flushedAttachments.update { it+event.id } })
            if(sent) repo.acknowledge(event,MessageRoute.YGGDRASIL)
            if(sent || event.id in repo.state.value.delivered) DirectAttachmentAttempt.DELIVERED else DirectAttachmentAttempt.FAILED
        } catch(e:CancellationException) { throw e } catch(_:Exception) { DirectAttachmentAttempt.FAILED }
        finally {
            attachmentTransfers.update { it-event.id };flushedAttachments.update { it-event.id }
            sendingAttachment.release()
        }
    }

    internal suspend fun sendRtcControl(peer:Peer,control:YggRtcControl,maySend:()->Boolean):Boolean {
        if(!maySend() || !hasActiveRoute(peer.id) || !control.validRemote()) return false
        val source=local ?: return false
        val target=destination(peer,SystemClock.elapsedRealtime()) ?: return false
        val id=control.id ?: return false
        return try {
            val packet=Packet(name="",status="",data=YGG_RTC_CONTROL_PREFIX+codec.encodeToString(YggRtcControl.serializer(),control))
            val sealed=repo.cloudCrypto.encrypt(peer,codec.encodeToString(Packet.serializer(),packet).encodeToByteArray())
            sealed.size<=MAX_YGG_PACKET && transmit(peer,source,target,waitForRoute=false,sealed=sealed,id=id,maySend=maySend,priority=true)
        } catch(e:CancellationException) { throw e }
        catch(_:Exception) { false }
    }

    suspend fun sendDiskReceipts(peer:Peer,ids:List<String>):Boolean {
        if(ids.isEmpty() || ids.size>48 || !hasActiveRoute(peer.id) || peers[peer.id]?.attachments!=true) return false
        val source=local ?: return false
        val target=destination(peer,SystemClock.elapsedRealtime()) ?: return false
        val nonce=app.submarine.core.newId()
        return try {
            val packet=Packet(name=repo.state.value.name,status="",data="$YGG_DISK_RECEIPTS_PREFIX$nonce:${ids.joinToString(",")}")
            val sealed=repo.cloudCrypto.encrypt(peer,codec.encodeToString(Packet.serializer(),packet).encodeToByteArray())
            transmit(peer,source,target,waitForRoute=false,sealed=sealed,id=nonce,reuseOnly=true)
        } catch(e:CancellationException) { throw e } catch(_:Exception) { false }
    }

    suspend fun announceGroupDiskReady(peer:Peer,group:String,eventId:String,maySend:()->Boolean):Boolean {
        if(!maySend() || !hasActiveRoute(peer.id) || !repo.state.value.canNotifyGroupDisk(repo.identity.id,peer.id,group)) return false
        val source=local ?: return false
        val target=destination(peer,SystemClock.elapsedRealtime()) ?: return false
        return try {
            val packet=Packet(name=repo.state.value.name,status="",data="$GROUP_DISK_READY_PREFIX$group:$eventId")
            val sealed=repo.cloudCrypto.encrypt(peer,codec.encodeToString(Packet.serializer(),packet).encodeToByteArray())
            transmit(peer,source,target,waitForRoute=false,sealed=sealed,id=eventId,maySend=maySend,reuseOnly=true)
        } catch(e:CancellationException) { throw e }
        catch(_:Exception) { false }
    }

    private suspend fun transmit(peer:Peer,source:LocalRoute,destination:String,waitForRoute:Boolean,
        sealed:ByteArray,id:String,maySend:()->Boolean={ true },priority:Boolean=false,reuseOnly:Boolean=false,isolated:Boolean=false,onFlushed:(()->Unit)?=null):Boolean {
        fun eligible()=maySend() && local===source && enabled()
        fun openAndExchange(cache:Boolean):Boolean {
            if(!eligible()) return false
            val connection=openSocket(peer.id,destination,source,waitForRoute) ?: return false
            if(eligible()) return exchange(connection,source,sealed,id,cache)
            runCatching { connection.socket.close() }
            return false
        }
        if(isolated) {
            if(!eligible()) return false
            val connection=openSocket(peer.id,destination,source,waitForRoute) ?: return false
            return coroutineScope {
                val timeout=launch(Dispatchers.IO) {
                    delay(75_000)
                    runCatching { connection.socket.close() }
                }
                try { if(eligible()) exchange(connection,source,sealed,id,cache=false,onFlushed=onFlushed) else false }
                finally { timeout.cancel(); runCatching { connection.socket.close() } }
            }
        }
        val lock=socketLock(peer.id)
        if(priority) {
            if(!lock.tryLock()) return openAndExchange(cache=false)
        } else if(reuseOnly) {
            if(!lock.tryLock()) return false
        } else lock.lock()
        try {
            if(!eligible()) return false
            val cached=recentSockets[peer.id]?.takeIf { it.destination==destination && it.route===source }
            val reused=if(cached!=null && recentSockets.remove(peer.id,cached)) {
                try { exchange(cached,source,sealed,id) }
                catch(_:java.io.IOException) { false }
            } else false
            return reused || (!reuseOnly && openAndExchange(cache=true))
        } finally { lock.unlock() }
    }

    private fun openSocket(peer:String,destination:String,source:LocalRoute,waitForRoute:Boolean):OpenSocket? {
        val raw=Socket()
        var established=false
        val startedAt=SystemClock.elapsedRealtime()
        var stage="route lookup"
        try {
            if(source.proxy!=null) {
                if(!isYggNode(destination)) return null
                val key=destination.removePrefix("key:").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                raw.connect(InetSocketAddress(LOOPBACK,source.proxy.port),500)
                raw.getOutputStream().apply { write(source.proxy.gate); write(key); flush() }
                raw.soTimeout=if(waitForRoute) 12_000 else 2_500
                if(raw.getInputStream().read()!=1) {
                    android.util.Log.d("SubmarineYgg","Overlay route unavailable after ${SystemClock.elapsedRealtime()-startedAt}ms")
                    return null
                }
            } else {
                val target=parseYggdrasilAddress(destination) ?: return null
                raw.bind(InetSocketAddress(checkNotNull(source.address),0))
                raw.connect(InetSocketAddress(target,YGG_PORT),900)
            }
            android.util.Log.d("SubmarineYgg","Route lookup completed in ${SystemClock.elapsedRealtime()-startedAt}ms")
            stage="TLS handshake"
            val context=repo.identity.context { setOf(peer) }
            val socket=context.socketFactory.createSocket(raw,"localhost",YGG_PORT,true) as SSLSocket
            socket.enabledProtocols=arrayOf("TLSv1.3")
            socket.soTimeout=if(source.proxy!=null && waitForRoute) 5_000 else if(source.proxy!=null) 2_500 else 1_500
            socket.startHandshake()
            established=true
            android.util.Log.d("SubmarineYgg","Authenticated socket ready in ${SystemClock.elapsedRealtime()-startedAt}ms")
            return OpenSocket(socket,peer,destination,source,SystemClock.elapsedRealtime())
        } catch(e:java.io.IOException) {
            android.util.Log.d("SubmarineYgg","$stage failed after ${SystemClock.elapsedRealtime()-startedAt}ms (${e.javaClass.simpleName})")
            throw e
        } finally {
            if(!established) runCatching { raw.close() }
        }
    }

    private fun exchange(connection:OpenSocket,source:LocalRoute,sealed:ByteArray,event:String,cache:Boolean=true,onFlushed:(()->Unit)?=null):Boolean {
        val socket=connection.socket
        var retain=false
        try {
            if(connection.idle.expired(SystemClock.elapsedRealtime(),focusedPeer==connection.peer,connection.remoteOpen,
                    repo.state.value.chatIdlePolicy,connection.remotePolicy)) return false
            socket.soTimeout=if(sealed.size>MAX_YGG_PACKET) 45_000 else 4_000
            DataOutputStream(socket.outputStream).apply {
                writeInt(sealed.size)
                write(sealed)
                flush()
            }
            onFlushed?.invoke()
            val input=DataInputStream(socket.inputStream)
            if(input.readUTF()!=event) return false
            connection.lastDeliveryAt=SystemClock.elapsedRealtime()
            connection.idle.activity(connection.lastDeliveryAt)
            if(local===source) verifiedPeer(connection.peer,connection.lastDeliveryAt)
            socket.soTimeout=350
            val reusable=runCatching {
                when(input.read()) {
                    YGG_FOCUS_ONLY -> {
                        input.readFocus().let { connection.remoteOpen=it!=0; connection.remoteTyping=it==2 }
                        connection.sharesPolicy=false
                        connection.remotePolicy=null
                        true
                    }
                    YGG_SHARED_IDLE_POLICY -> {
                        input.readFocus().let { connection.remoteOpen=it!=0; connection.remoteTyping=it==2 }
                        connection.remotePolicy=input.readIdlePolicy()
                        connection.sharesPolicy=true
                        true
                    }
                    else -> false
                }
            }.getOrDefault(false)
            if(reusable && local===source && enabled()) {
                verifiedPeer(connection.peer,connection.lastDeliveryAt,connection.remoteTyping)
                connection.probeAt=minOf(connection.probeAt,connection.lastDeliveryAt+probeInterval(connection.peer,connection.remoteOpen))
                if(cache) retain=retainSocket(connection,replace=true)
            }
            return true
        } finally {
            if(!retain) runCatching { socket.close() }
        }
    }

    private fun retainSocket(connection:OpenSocket,replace:Boolean):Boolean = synchronized(recentSockets) {
        if(local!==connection.route || !enabled()) return@synchronized false
        if(replace) recentSockets.put(connection.peer,connection)?.let { runCatching { it.socket.close() } }
        else if(recentSockets.putIfAbsent(connection.peer,connection)!=null) return@synchronized false
        if(recentSockets.size>YGG_CACHED_CONNECTIONS) {
            recentSockets.values.filter { it!==connection }.minByOrNull { it.lastDeliveryAt }?.let {
                if(recentSockets.remove(it.peer,it)) runCatching { it.socket.close() }
            }
        }
        if(local===connection.route) true
        else { recentSockets.remove(connection.peer,connection); false }
    }

    // The returned endpoint is bound to the identity authenticated by mutual TLS.
    // It is a routing hint only; the reverse connection still verifies that identity.
    private fun learnAuthenticatedEndpoint(peer:String,value:String) {
        if(!isYggNode(value) && parseYggdrasilAddress(value)==null) return
        val now=SystemClock.elapsedRealtime()
        val previous=peers[peer]
        peers[peer]=Endpoint(value,now+YGG_ADDRESS_TTL,previous?.attachments==true)
        if(previous?.destination!=value) { nextDial.remove(peer); dialFailures.remove(peer) }
    }

    private fun refreshFocus(connection:OpenSocket,timeoutMillis:Int=2_500) {
        recentSockets.remove(connection.peer,connection)
        val startedAt=SystemClock.elapsedRealtime()
        var retained=false
        try {
            if(!enabled() || local!==connection.route) return
            connection.socket.soTimeout=timeoutMillis
            val localPolicy=repo.state.value.chatIdlePolicy
            val output=DataOutputStream(connection.socket.outputStream)
            val advertise=connection.sharesPolicy && focusedPeer==connection.peer && connection.endpointSupported!=false
            output.apply {
                writeInt(if(connection.sharesPolicy) -1 else 0)
                writeFocus(connection.peer,advertise)
                if(connection.sharesPolicy) writeIdlePolicy(localPolicy)
                flush()
            }
            val input=DataInputStream(connection.socket.inputStream)
            val flags=input.readFocus()
            val focus=flags and 0x7f
            connection.remoteOpen=focus!=0
            connection.remoteTyping=focus==2
            if(connection.sharesPolicy) connection.remotePolicy=input.readIdlePolicy()
            if(advertise) connection.endpointSupported=flags and YGG_FOCUS_ENDPOINT!=0
            if(advertise && connection.endpointSupported==true) {
                learnAuthenticatedEndpoint(connection.peer,input.readUTF())
                output.writeUTF(connection.route.destination)
                output.flush()
            }
            val refreshedAt=SystemClock.elapsedRealtime()
            connection.probeAt=refreshedAt+probeInterval(connection.peer,connection.remoteOpen)
            if(!connection.idle.expired(refreshedAt,focusedPeer==connection.peer,connection.remoteOpen,
                    localPolicy,connection.remotePolicy)) {
                retained=retainSocket(connection,replace=false)
                if(retained) verifiedPeer(connection.peer,refreshedAt,connection.remoteTyping,(refreshedAt-startedAt).coerceIn(0L,120_000L).toInt())
            }
        } catch(_:java.io.IOException) { /* A closed or expired socket is replaced on the next send. */ }
        finally { if(!retained) {
            runCatching { connection.socket.close() }
            invalidatePeerRoute(connection.peer,startedAt)
        } }
    }

    suspend fun sendTypingUpdates() {
        var announced:String?=null
        while(kotlinx.coroutines.currentCoroutineContext().isActive) {
            val now=SystemClock.elapsedRealtime()
            val peer=focusedPeer?.takeIf { typingFor(it,now) && it in active.value }
            val target=peer ?: announced
            if(target!=null && enabled()) {
                val lock=socketLock(target)
                if(lock.tryLock()) try {
                    val source=local
                    val contact=repo.state.value.peers.firstOrNull { it.id==target }
                    val address=contact?.let { destination(it,now) }
                    if(source!=null && address!=null) {
                        val cached=recentSockets[target]?.takeIf { it.route===source && it.destination==address }
                        val connection=cached ?: if(peer!=null) {
                            try { openSocket(target,address,source,waitForRoute=false)?.apply { sharesPolicy=true } }
                            catch(_:java.io.IOException) { null }
                        } else null
                        connection?.let { refreshFocus(it) }
                    }
                    announced=peer
                } finally { lock.unlock() }
            } else announced=null
            delay(1_200L)
        }
    }

    /** Establish the authenticated channel even when Disk has already acknowledged the latest message. */
    private fun needsOutgoingSocket(peer:String):Boolean =
        recentSockets[peer]?.socket?.isClosed!=false && (nextDial[peer] ?: 0L)<=SystemClock.elapsedRealtime()

    private suspend fun probeMessageRoute(peer:Peer,wanted:()->Boolean) {
        if(!wanted() || !needsOutgoingSocket(peer.id) || !canDispatch(peer)) return
        val source=local ?: return
        val startedAt=SystemClock.elapsedRealtime()
        val target=destination(peer,startedAt) ?: return
        val lock=socketLock(peer.id)
        if(!lock.tryLock()) return
        try {
            if(!wanted() || !needsOutgoingSocket(peer.id) || local!==source || !canDispatch(peer)) return
            connectingPeers.update { it+peer.id }
            android.util.Log.d("SubmarineYgg","Direct route probe started")
            recentSockets[peer.id]?.let { if(it.socket.isClosed) recentSockets.remove(peer.id,it) }
            val connection=recentSockets[peer.id]?.takeIf { it.route===source && it.destination==target }
                ?: openSocket(peer.id,target,source,waitForRoute=true)?.apply { sharesPolicy=true }
            if(connection!=null) refreshFocus(connection,timeoutMillis=5_000)
            if(!recentSockets.containsKey(peer.id)) {
                if(hasActiveRoute(peer.id)) nextDial[peer.id]=SystemClock.elapsedRealtime()+5_000L
                else deferRouteRetry(peer.id,startedAt,waitForRoute=true)
            }
            else {
                android.util.Log.d("SubmarineYgg","Direct route verified in ${SystemClock.elapsedRealtime()-startedAt}ms")
                if(source.proxy!=null) try { repo.rememberSuccessfulYggRoute(peer.id,target) }
                catch(e:CancellationException) { throw e } catch(_:Exception) { /* Route hints are optional. */ }
            }
        } catch(e:CancellationException) { throw e }
        catch(e:Exception) {
            android.util.Log.d("SubmarineYgg","Direct route probe failed: ${e.javaClass.simpleName}")
            deferRouteRetry(peer.id,startedAt,waitForRoute=true)
        } finally {
            connectingPeers.update { it-peer.id }
            lock.unlock()
        }
    }
    suspend fun sendQueued(allowGroupTraffic:()->Boolean={ true },alreadyUploaded:()->Set<String> = { emptySet() },
        shouldProbe:(Peer)->Boolean={ false },shouldTry:(Peer)->Boolean)=coroutineScope {
        val workers=mutableMapOf<String,kotlinx.coroutines.Job>()
        var nextGroupAlternative=0L
        while(isActive) {
            workers.entries.removeAll { !it.value.isActive }
            if(enabled() && local!=null) {
                val state=repo.state.value
                val targets=state.peers.filter {
                    (it.diskUrl.isEmpty() || state.directMessagePriority!=DirectMessagePriority.WEBRTC || hasActiveRoute(it.id)) &&
                        shouldTry(it)
                }.associateBy { it.id }
                val now=System.currentTimeMillis()
                val uploaded=alreadyUploaded()
                val queued=state.outbox.asSequence().mapNotNull(state.events::eventById).mapNotNull { event ->
                    if(event.id in state.delivered || !event.canUseInternetMessages()) return@mapNotNull null
                    // Recent pending traffic in an open dialog may also establish a route after Disk publication.
                    if(event.id in uploaded && !hasActiveRoute(event.chatId) &&
                        !(focusedPeer==event.chatId && BackgroundConnection.visible && now-event.timestamp in -60_000L..YGG_FOCUSED_RECOVERY_WINDOW)) return@mapNotNull null
                    val peer=if(event.isDirectGroupTraffic()) {
                        if(!allowGroupTraffic() || !groupDirectAttemptIsFresh(event,now) && !hasActiveRoute(event.chatId)) return@mapNotNull null
                        targets[event.chatId] ?: state.groupDirectPeer(repo.identity.id,event.chatId)
                            ?.takeIf { shouldTry(it) && state.allowsScopedGroupEvent(repo.identity.id,it.id,event) }
                    } else targets[event.chatId]
                    peer?.let { it to event }
                }
                val focused=focusedPeer?.let { id -> targets[id] ?: state.peers.firstOrNull { it.id==id && shouldProbe(it) } }
                val alternateOnly=focused!=null && focused.id !in targets
                val elapsed=SystemClock.elapsedRealtime()
                val focusNeedsRoute=focused!=null && needsOutgoingSocket(focused.id) && BackgroundConnection.visible &&
                    (!alternateOnly || (alternativeProbeAt[focused.id] ?: 0L)<=elapsed) &&
                    (hasActiveRoute(focused.id) || recentFocusedChatActivity(state,focused.id,now) || state.directProbeOnOpen || alternateOnly)
                val focusedCandidate=focused?.let { peer -> queued.firstOrNull { it.first.id==peer.id } }
                    ?.takeIf { it.first.id !in workers && canDispatch(it.first) }
                if(focused!=null && focusNeedsRoute && focused.id !in workers &&
                    workers.size<4 && allowGroupTraffic() && canDispatch(focused)) {
                    if(alternateOnly) alternativeProbeAt[focused.id]=elapsed+60_000L
                    workers[focused.id]=launch { probeMessageRoute(focused) { focusedPeer==focused.id && allowGroupTraffic() } }
                }
                // Compare an established group route with its alternative only for recent traffic,
                // and leave most of the lanes available for delivering the group's messages.
                if(focusedPeer==null && state.directMessagePriority==DirectMessagePriority.AUTO &&
                    BackgroundConnection.visible && allowGroupTraffic() && workers.size<3 && elapsed>=nextGroupAlternative) {
                    alternativeProbeAt.entries.removeAll { it.value<=elapsed }
                    val alternate=state.outbox.takeLast(128).asReversed().asSequence().mapNotNull(state.events::eventById)
                        .filter { it.isDirectGroupTraffic() && it.id !in state.delivered && groupDirectAttemptIsFresh(it,now) }
                        .mapNotNull { event -> state.peers.firstOrNull { it.id==event.chatId } ?: state.groupDirectPeer(repo.identity.id,event.chatId) }
                        .firstOrNull { it.id !in workers && shouldProbe(it) && needsOutgoingSocket(it.id) && canDispatch(it) &&
                            (alternativeProbeAt[it.id] ?: 0L)<=elapsed }
                    if(alternate!=null) {
                        nextGroupAlternative=elapsed+10_000L
                        alternativeProbeAt[alternate.id]=elapsed+60_000L
                        workers[alternate.id]=launch { probeMessageRoute(alternate) {
                            focusedPeer==null && BackgroundConnection.visible && allowGroupTraffic() && shouldProbe(alternate)
                        } }
                    }
                }
                // Leave one lane available for route recovery in the active conversation rather than
                // filling all four lanes with pending group or background contact traffic.
                val reserve=if(focused!=null && focusNeedsRoute && focused.id !in workers && focusedCandidate==null) 1 else 0
                val firstByPeer=(listOfNotNull(focusedCandidate).asSequence()+queued)
                    .distinctBy { it.first.id }.filter { it.first.id !in workers && canDispatch(it.first) }
                    .take((4-workers.size-reserve).coerceAtLeast(0)).toList()
                firstByPeer.forEach { (peer,_) ->
                    workers[peer.id]=launch {
                        val limit=if(hasActiveRoute(peer.id)) 8 else 1
                        for((_,event) in queued.filter { it.first.id==peer.id }.take(limit)) {
                            if(!shouldTry(peer) || event.isDirectGroupTraffic() && !allowGroupTraffic()) break
                            if(!send(peer,event,waitForRoute=peer.diskUrl.isEmpty() || focusedPeer==peer.id)) break
                        }
                    }
                }
            }
            delay(1_000)
        }
    }

    private suspend fun receive(socket:SSLSocket) {
        if(!enabled()) return
        socket.soTimeout=if(local?.proxy!=null) 5_000 else 1_500
        socket.startHandshake()
        val identity=authenticatedIdentity(socket.session.peerCertificates.map { it as X509Certificate })
        val input=DataInputStream(socket.inputStream)
        val idle=ChatIdleWindow(SystemClock.elapsedRealtime())
        var remoteOpen=false
        var remotePolicy:ChatIdlePolicy?=null
        socket.soTimeout=YGG_FOCUS_TIMEOUT
        while(enabled()) {
            val state=repo.state.value
            val peer=transportPeer(state,identity) ?: return
            val personal=state.peers.any { it.id==identity }
            val size=try { input.readInt() }
                catch(_:java.io.EOFException) { return }
                catch(_:SocketTimeoutException) { return }
            val sharedPolicy=size==-1
            val focusFrame=size==0 || sharedPolicy
            val focusFlags=if(focusFrame) input.readFocus() else 0
            val focus=focusFlags and 0x7f
            if(focusFrame) remoteOpen=focus!=0
            if(sharedPolicy) remotePolicy=input.readIdlePolicy()
            val localPolicy=repo.state.value.chatIdlePolicy
            if(idle.expired(SystemClock.elapsedRealtime(),focusedPeer==identity,remoteOpen,localPolicy,remotePolicy)) return
            if(focusFrame) {
                val endpoint=localAddress()
                val exchangeEndpoint=sharedPolicy && focusFlags and YGG_FOCUS_ENDPOINT!=0 && endpoint!=null
                DataOutputStream(socket.outputStream).apply {
                    writeFocus(identity,exchangeEndpoint)
                    if(sharedPolicy) writeIdlePolicy(localPolicy)
                    if(exchangeEndpoint) writeUTF(checkNotNull(endpoint))
                    flush()
                }
                if(exchangeEndpoint) learnAuthenticatedEndpoint(identity,input.readUTF())
                verifiedPeer(identity,SystemClock.elapsedRealtime(),focus==2)
                continue
            }
            require(size in 1..(if(personal) MAX_ENVELOPE else MAX_YGG_PACKET))
            val large=size>MAX_YGG_PACKET
            val transferStarted=SystemClock.elapsedRealtime()
            // The encrypted size is all the receiver knows until authentication
            // of the payload. Only substantial direct transfers merit the notice.
            val substantial=size>=LARGE_INCOMING_ATTACHMENT*4/3
            var announcing=false
            var acquired=false
            try {
            if(large && withTimeoutOrNull(30_000L) { receivingAttachment.acquire();acquired=true;true }!=true) return
            if(substantial) {
                repo.anonymousIncomingAttachment(identity,true)
                announcing=true
            }
            val sealed=ByteArray(size).also { input.readFully(it) }
            val packet=codec.decodeFromString(Packet.serializer(),repo.cloudCrypto.decrypt(peer,sealed).decodeToString())
            if(!enabled() || packet.macros!=null) return
            packet.yggEndpoint?.let { learnAuthenticatedEndpoint(identity,it) }
            val acknowledged=if(packet.call!=null) {
                if(packet.event!=null || !personal) return
                val signal=packet.callWithInvitation()?.takeIf { validCallSignal(it) } ?: return
                acceptCall(peer.id,signal)?.takeIf { it==signal.id }
            } else if(packet.event==null && packet.data?.startsWith(YGG_RTC_CONTROL_PREFIX)==true) {
                if(!personal || large) return
                val control=codec.decodeFromString(YggRtcControl.serializer(),packet.data.removePrefix(YGG_RTC_CONTROL_PREFIX))
                if(!control.validRemote() || !acceptRtcControl(identity,control)) return
                control.id
            } else if(packet.event==null && packet.data?.startsWith(YGG_DISK_RECEIPTS_PREFIX)==true) {
                val receipt=packet.data.removePrefix(YGG_DISK_RECEIPTS_PREFIX)
                val nonce=receipt.substringBefore(':')
                val ids=receipt.substringAfter(':',"").split(',')
                if(!app.submarine.core.validId(nonce) || !repo.acknowledgeDiskReceipts(peer.id,ids)) return
                nonce
            } else if(packet.event==null && packet.data?.startsWith(GROUP_DISK_READY_PREFIX)==true) {
                val notice=packet.data.removePrefix(GROUP_DISK_READY_PREFIX)
                val group=notice.substringBefore(':')
                val eventId=notice.substringAfter(':',"")
                if(!app.submarine.core.validId(eventId) || !state.canNotifyGroupDisk(repo.identity.id,identity,group)) return
                onGroupDiskReady(identity)
                eventId
            } else {
                val event=packet.event ?: return
                val attachment=event.attachment
                if(attachment!=null) {
                    if(!personal || event.kind !in setOf(Kind.MESSAGE,Kind.EDIT) || packet.data==null ||
                        attachment.size !in 1..MAX_ATTACHMENT) return
                    if(event.kind==Kind.MESSAGE) repo.expectIncomingAttachment(identity,event.id,text=event.text,
                        immediate=SystemClock.elapsedRealtime()-transferStarted>=700)
                } else if(large || packet.data!=null || !event.canUseInternetMessages() || (!personal && !event.isDirectGroupTraffic())) return
                repo.receive(peer.id,packet).acknowledgment
            } ?: return
            val receivedAt=SystemClock.elapsedRealtime()
            idle.activity(receivedAt)
            verifiedPeer(identity,receivedAt,packet.typing)
            DataOutputStream(socket.outputStream).apply {
                writeUTF(acknowledged)
                writeByte(YGG_SHARED_IDLE_POLICY)
                writeFocus(identity)
                writeIdlePolicy(localPolicy)
                flush()
            }
            } finally {
                if(announcing) repo.anonymousIncomingAttachment(identity,false)
                if(acquired) receivingAttachment.release()
            }
        }
    }

    // Old clients read this byte as a boolean, so 2 still means the chat is open.
    private fun DataOutputStream.writeFocus(peer:String,endpoint:Boolean=false) {
        val focus=if(focusedPeer!=peer) 0 else if(typingFor(peer,SystemClock.elapsedRealtime())) 2 else 1
        writeByte(focus or if(endpoint) YGG_FOCUS_ENDPOINT else 0)
    }

    private fun DataInputStream.readFocus()=readUnsignedByte()

    private fun DataInputStream.readIdlePolicy()=ChatIdlePolicy(readUnsignedByte(),readUnsignedByte()).normalized()

    private fun DataOutputStream.writeIdlePolicy(policy:ChatIdlePolicy) {
        val normalized=policy.normalized()
        writeByte(normalized.closedMinutes)
        writeByte(normalized.openMinutes)
    }

    private fun findLocalAddress():Inet6Address?=runCatching {
        NetworkInterface.getNetworkInterfaces()?.asSequence().orEmpty()
            .filter { it.isUp }
            .flatMap { it.inetAddresses.asSequence() }
            .mapNotNull { parseYggdrasilAddress(it.hostAddress.substringBefore('%')) }
            .minByOrNull { it.hostAddress }
    }.getOrNull()
}
