package app.submarine.net

import android.util.Base64
import android.os.SystemClock
import app.submarine.core.*
import app.submarine.data.Repository
import app.submarine.BackgroundConnection
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.encodeToString
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

data class LinkState(val connected: Boolean = false, val detail: String = "Ожидаем соединение", val typingUntil: Long = 0,
    val connecting:Boolean=false,val connectedSince:Long=0,val internetDetails:InternetLinkDetails?=null,val viaYggdrasil:Boolean=false,
    val lastLanActivity:Long=0,val quality:DirectRouteQuality?=null)
data class InternetLinkDetails(val protocol:String?,val relayed:Boolean?,val rttMs:Int?,val usable:Boolean=true)

internal const val DIRECT_TYPING_TTL_MS = 5_500L
internal const val LARGE_INCOMING_ATTACHMENT = 2 * 1024 * 1024

internal fun isLargeDirectAttachmentFrame(bytes:ByteArray,prefixSize:Int,alreadyReceived:(String)->Boolean={false}):Boolean {
    if(bytes.size<LARGE_INCOMING_ATTACHMENT*4/3 || prefixSize>=bytes.size) return false
    val prefix=bytes.decodeToString(endIndex=prefixSize)
    // The TLS packet puts attachment metadata ahead of its Base64 body.
    val data=prefix.indexOf(",\"data\":\"")
    if(data<0) return false
    val event=runCatching { codec.decodeFromString<Packet>(prefix.substring(0,data)+"}").event }.getOrNull()
    return event!=null && event.albumId.isEmpty() && event.kind in setOf(Kind.MESSAGE,Kind.EDIT) &&
        (event.attachment?.size ?: 0)>=LARGE_INCOMING_ATTACHMENT && !alreadyReceived(event.id)
}
internal fun Peer.usesConfiguredTls(ownDiskConfigured:Boolean):Boolean =
    host.isNotBlank() && (!ownDiskConfigured || diskUrl.isEmpty() || encryptionKey.isEmpty())
/** Foreground-only direct TLS transport. No central service and no implicit trust on first use. */
class DirectTransport(private val repo: Repository,private val listenPort:Int=DEFAULT_PORT) {
    internal val messageClaims=DirectMessageClaims()
    private val autoRoutes=AutoDirectRouteSelector()
    internal val yggdrasil=YggdrasilTransport(repo,acceptCall=::receiveSignal,onGroupDiskReady={ peer -> disk?.wakeForGroupDiskNotice(peer) },claims=messageClaims,
        acceptRtcControl={ peer,control -> disk?.acceptYggRtcControl(peer,control)==true })
    // Short-lived call signaling only. Never replay a ringing invitation from the message outbox.
    var disk: DiskTransport? = null
    fun acceptCloudSignal(peer: String,signal: CallSignal):String? = receiveSignal(peer,signal)
    var onCallSignal: ((String,CallSignal)->Unit)? = null
    private val callQueue = java.util.concurrent.CopyOnWriteArrayList<Pair<String,CallSignal>>()
    private data class YggCallAttempt(val peer:String,val signal:CallSignal,val regularRoute:Boolean,val due:Long,
        val retryDelay:Long=1_000L)
    private val yggCalls=ConcurrentHashMap<String,YggCallAttempt>()
    private val yggCallWake=Channel<Unit>(Channel.CONFLATED)
    private val signalWake=MutableStateFlow(0L)
    private val receivedSignals = java.util.concurrent.ConcurrentHashMap<String,Long>()
    private val recentOffers=android.util.LruCache<String,ArrayDeque<Long>>(128)
    fun signal(peer: String,signal: CallSignal) {
        require(validCallSignal(signal))
        val target=checkNotNull(repo.state.value.peers.find { it.id==peer })
        val diskRoute=disk?.takeIf { target.diskUrl.isNotEmpty() }
        val lanRoute=!BackgroundConnection.directRestrictedNow() && target.host.isNotBlank()
        val overlay=yggdrasil.supportsCalls(target)
        val backup=if(overlay) {
            yggCalls.entries.removeIf { !validCallSignal(it.value.signal) }
            if(yggCalls.size<256) {
                val regular=diskRoute!=null || lanRoute
                YggCallAttempt(peer,signal,regular,SystemClock.elapsedRealtime()+if(regular) 1_800L else 0L)
                    .also { yggCalls[signal.id]=it; yggCallWake.trySend(Unit) }
            } else null
        } else null
        var regular=false
        if(diskRoute!=null) {
            if(backup!=null) regular=runCatching { diskRoute.signal(peer,signal) }.isSuccess
            else { diskRoute.signal(peer,signal); regular=true }
        } else if(lanRoute) {
            callQueue.removeIf { !validCallSignal(it.second) }
            if(callQueue.size<256) {
                callQueue.add(peer to signal)
                signalWake.update { it+1 }
                regular=true
            }
        }
        if(backup!=null) {
            if(!regular && backup.regularRoute) yggCalls.replace(signal.id,backup,
                backup.copy(regularRoute=false,due=SystemClock.elapsedRealtime()))
            return
        }
        check(regular) { "Нет доступного канала сигнализации вызова" }
    }

    fun discardCall(peer:String,id:String) {
        disk?.discardCall(peer,id)
        callQueue.removeIf { it.first==peer && it.second.callId==id }
        yggCalls.entries.removeIf { it.value.peer==peer && it.value.signal.callId==id }
    }

    internal fun callSignalDelivered(peer:String,id:String) {
        yggCalls.remove(id)
        callQueue.removeIf { it.first==peer && it.second.id==id }
        disk?.discardSignal(peer,id)
    }

    private suspend fun sendYggCalls()=coroutineScope {
        while(isActive) {
            val now=SystemClock.elapsedRealtime()
            val state=repo.state.value
            yggCalls.entries.removeIf { !validCallSignal(it.value.signal) }
            if(yggCalls.isEmpty()) {
                yggCallWake.receive()
                continue
            }
            val queued=yggCalls.values.sortedWith(compareBy<YggCallAttempt> { when(it.signal.kind) {
                CallSignalKind.END,CallSignalKind.BUSY -> 0
                CallSignalKind.OFFER,CallSignalKind.ANSWER -> 1
                CallSignalKind.ICE -> 2
            } }.thenBy { it.signal.createdAt }).distinctBy { it.peer }
                .filter { it.due<=now }.take(4)
            coroutineScope {
                queued.forEach { pending -> launch {
                    if(yggCalls[pending.signal.id]!==pending) return@launch
                    val target=state.peers.firstOrNull { it.id==pending.peer } ?: return@launch
                    val delivered=yggdrasil.sendCall(target,pending.signal,waitForRoute=!pending.regularRoute) {
                        yggCalls[pending.signal.id]===pending
                    }
                    if(delivered) callSignalDelivered(pending.peer,pending.signal.id)
                    else yggCalls.replace(pending.signal.id,pending,pending.copy(
                        due=SystemClock.elapsedRealtime()+pending.retryDelay,retryDelay=(pending.retryDelay*2).coerceAtMost(5_000)))
                } }
            }
            delay(250)
        }
    }
    @Synchronized private fun receiveSignal(peer: String,signal: CallSignal): String? {
        if(!validCallSignal(signal)) return null
        receivedSignals.entries.removeIf { it.value < System.currentTimeMillis()-CALL_SIGNAL_TTL_MS }
        if(receivedSignals.putIfAbsent("$peer/${signal.id}",signal.createdAt)!=null || !repo.state.value.callsEnabled) return signal.id
        if(signal.kind==CallSignalKind.OFFER) {
            val now=SystemClock.elapsedRealtime()
            val times=recentOffers.get(peer) ?: ArrayDeque<Long>().also { recentOffers.put(peer,it) }
            while(times.firstOrNull()?.let { now-it>=60_000L }==true) times.removeFirst()
            if(times.size>=8) return signal.id
            times.addLast(now)
        }
        onCallSignal?.invoke(peer,signal)
        return signal.id
    }
    val links = MutableStateFlow<Map<String, LinkState>>(emptyMap())
    private fun confirmedWebRtc(link:LinkState?) = link?.connected==true &&
        link.internetDetails?.relayed==false && link.internetDetails.usable

    private fun preferredRoute(peer:String,priority:DirectMessagePriority,regular:LinkState?,overlay:YggdrasilTransport.ActivePeer?,
        rtcEnabled:Boolean,yggEnabled:Boolean):DirectRoute {
        return priority.manualRoute() ?: autoRoutes.choose(peer,
            DirectRouteObservation(rtcEnabled && confirmedWebRtc(regular),regular?.quality),
            DirectRouteObservation(yggEnabled && overlay!=null && yggdrasil.hasActiveRoute(peer),overlay?.quality),
            SystemClock.elapsedRealtime()) ?: DirectRoute.WEBRTC
    }

    internal fun preferredMessageRoute(peer:String,priority:DirectMessagePriority=repo.state.value.directMessagePriority):DirectRoute {
        val state=repo.state.value
        return preferredRoute(peer,priority,links.value[peer],yggdrasil.activePeers.value[peer],state.internetMessages,state.yggdrasilEnabled)
    }

    internal val visibleLinks=combine(links,yggdrasil.activePeers,yggdrasil.connectingPeers,
        repo.state.map { Triple(it.directMessagePriority,it.internetMessages,it.yggdrasilEnabled) }.distinctUntilChanged()) { regular, overlay, connecting, (priority,rtcEnabled,yggEnabled) ->
        val result=regular.mapValues { (_,link) ->
            if(link.internetDetails?.usable==false) link.copy(connected=false,connecting=true) else link
        }.toMutableMap()
        for(peer in regular.keys+overlay.keys+connecting) {
            val existing=result[peer]
            val verified=overlay[peer].takeIf { yggEnabled && yggdrasil.hasActiveRoute(peer) }
            val preferred=preferredRoute(peer,priority,regular[peer],verified,rtcEnabled,yggEnabled)
            if(verified!=null) {
                if(existing?.connected==true && (existing.lastLanActivity>0 || preferred==DirectRoute.WEBRTC)) {
                    result[peer]=existing.copy(typingUntil=maxOf(existing.typingUntil,verified.typingUntil))
                } else {
                    result[peer]=LinkState(connected=true,detail="Yggdrasil · TLS 1.3",
                        typingUntil=maxOf(existing?.typingUntil ?: 0L,verified.typingUntil),connectedSince=verified.since,viaYggdrasil=true,
                        internetDetails=InternetLinkDetails("tls",false,verified.quality?.rttMs?.toInt()),quality=verified.quality)
                }
            } else if(yggEnabled && peer in connecting && existing?.connected!=true) {
                result[peer]=LinkState(connecting=true,viaYggdrasil=true)
            }
        }
        result.toMap()
    }
    internal fun hasDirectWebRtc(peer:String):Boolean = confirmedWebRtc(links.value[peer])

    private val incomingLargeAttachments=MutableStateFlow<Map<String,Int>>(emptyMap())
    internal val receivingLargeAttachments=incomingLargeAttachments.asStateFlow()
    val listener = MutableStateFlow("Остановлен")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var running: Job? = null
    private var server: SSLServerSocket? = null
    private val sockets = ConcurrentHashMap.newKeySet<SSLSocket>()
    private val permits = Semaphore(4)
    private val typing = MutableStateFlow<Pair<String, Long>?>(null)

    fun noteTyping(peer: String, active: Boolean) {
        if(BackgroundConnection.directRestrictedNow()) return
        val state = repo.state.value
        yggdrasil.noteTyping(peer,active && state.sendTypingStatus)
        if(state.internetMessages) disk?.noteInternetTyping(peer,active && state.sendTypingStatus)
        if (active && state.sendTypingStatus && state.peers.any { it.id == peer && it.diskUrl.isEmpty() }) {
            typing.value = peer to (SystemClock.elapsedRealtime() + 4_000)
        } else {
            typing.update { it?.takeUnless { entry -> entry.first == peer } }
        }
    }

    internal fun internetLink(peer:String,typing:Boolean?) {
        links.update {
            if(typing==null) it-peer else it+(peer to LinkState(
                connected=true,detail="WebRTC · ICE / STUN",
                typingUntil=if(typing) SystemClock.elapsedRealtime()+DIRECT_TYPING_TTL_MS else 0,
                connectedSince=it[peer]?.connectedSince?.takeIf { since -> since>0 } ?: SystemClock.elapsedRealtime(),
                internetDetails=it[peer]?.internetDetails,quality=it[peer]?.quality
            ))
        }
    }

    internal fun internetConnecting(peer:String) {
        if(!BackgroundConnection.directRestrictedNow()) links.update { it + (peer to LinkState(connecting=true)) }
    }

    internal fun internetRoute(peer:String,details:InternetLinkDetails) {
        links.update { states ->
            val link=states[peer]?.takeIf { it.connected } ?: return@update states
            val quality=if(details.usable && details.relayed==false) {
                details.rttMs?.let { DirectRouteQuality.sample(link.quality,it,SystemClock.elapsedRealtime()) } ?: link.quality
            } else null
            states+(peer to link.copy(detail=if(details.relayed==true) "WebRTC · ICE" else link.detail,internetDetails=details,quality=quality))
        }
    }

    internal fun internetDeliveryFailed(peer:String) {
        links.update { states ->
            val link=states[peer]?.takeIf(::confirmedWebRtc) ?: return@update states
            states+(peer to link.copy(quality=DirectRouteQuality.failed(link.quality,SystemClock.elapsedRealtime())))
        }
    }

    private fun typingFor(peer: String): Boolean {
        if (!app.submarine.BackgroundConnection.visible || !repo.state.value.sendTypingStatus) return false
        return typing.value?.let { it.first == peer && it.second > SystemClock.elapsedRealtime() } == true
    }

    private fun online(peer: String, remoteTyping: Boolean, exchangedMessage:Boolean) {
        val now=SystemClock.elapsedRealtime()
        val until = if (remoteTyping && repo.state.value.peers.any { it.id == peer && it.diskUrl.isEmpty() }) {
            SystemClock.elapsedRealtime() + DIRECT_TYPING_TTL_MS
        } else 0
        links.update { it + (peer to LinkState(connected = true, detail = "TLS 1.3 · ключ проверен", typingUntil = until,
            connectedSince=it[peer]?.connectedSince?.takeIf { since -> since>0 } ?: now,
            lastLanActivity=if(exchangedMessage) now else it[peer]?.lastLanActivity?.takeIf { last -> last>0 } ?: now)) }
    }
    @Synchronized fun start() {
        if(running?.isActive == true || !repo.ready.value) return
        disk?.start()
        running = scope.launch {
            supervisorScope {
                if(!app.submarine.BuildConfig.GROUP_BOT) {
                    launch { yggdrasil.listen() }
                    launch { yggdrasil.sendTypingUpdates() }
                    launch { sendYggCalls() }
                    launch {
                        yggdrasil.sendQueued(allowGroupTraffic={ disk?.callHandshakeInProgress()!=true },alreadyUploaded={ disk?.uploaded?.value.orEmpty() },
                            shouldProbe={ peer ->
                                val state=repo.state.value
                                state.directMessagePriority==DirectMessagePriority.AUTO && hasDirectWebRtc(peer.id) &&
                                    !peer.usesConfiguredTls(state.diskUrl.isNotEmpty())
                            }) { peer ->
                            val state=repo.state.value
                            val active=links.value[peer.id]
                            active?.connected!=true || active.internetDetails?.usable==false ||
                                (preferredMessageRoute(peer.id)==DirectRoute.YGGDRASIL && !peer.usesConfiguredTls(state.diskUrl.isNotEmpty()))
                        }
                    }
                }
                var listenerJob: Job? = null
                val peers = mutableMapOf<String,Job>()
                combine(repo.state,BackgroundConnection.directRestricted) { state, restricted ->
                    restricted to state.peers.filter { it.usesConfiguredTls(state.diskUrl.isNotEmpty()) }
                }.distinctUntilChanged().collect { (restricted, configuredPeers) ->
                    val directPeers = if(restricted) emptyList() else configuredPeers
                    val directIds=directPeers.mapTo(hashSetOf()) { it.id }
                    (peers.keys-directIds).forEach { peers.remove(it)?.cancel() }
                    if(restricted) {
                        sockets.forEach { runCatching { it.close() } }
                        typing.value=null
                        listener.value="Обмен через Яндекс Диск"
                        links.update { states -> states.filterValues { !it.connected && !it.connecting } }
                    }
                    val legacy = directPeers.isNotEmpty()
                    if(legacy && listenerJob?.isActive != true) listenerJob = launch { listen() }
                    if(!legacy && listenerJob != null) { listenerJob?.cancel(); listenerJob = null; runCatching { server?.close() }; server = null }

                    directPeers.forEach { peer -> if(peers[peer.id]?.isActive != true) peers[peer.id] = launch {
                        var idleInterval=4000L
                        var failures=0
                        while(isActive) {
                            val beforeExchange=repo.state.value
                            val current=beforeExchange.peers.find { it.id==peer.id && it.usesConfiguredTls(beforeExchange.diskUrl.isNotEmpty()) } ?: break
                            val signalVersion=signalWake.value
                            val wasTyping = typingFor(peer.id)
                            try {
                                permits.withPermit { if(!BackgroundConnection.directRestrictedNow()) exchange(current) }
                                failures=0
                            }
                            catch (e: CancellationException) { throw e }
                            catch (e: Exception) {
                                failures=(failures+1).coerceAtMost(4)
                                links.update { it + (peer.id to LinkState(detail = if(e is javax.net.ssl.SSLException) "Не удалось подтвердить ключ. Обменяйтесь приглашениями." else "Нет прямого маршрута. Очередь сохранена.")) }
                            }
                            val pending = callQueue.any { it.first == peer.id } || repo.state.value.events.any {
                                it.chatId==peer.id && it.id in repo.state.value.outbox && !(it.attachment!=null && it.isGroupWire("meshLine"))
                            }
                            val stateNow=repo.state.value
                            val limit=stateNow.backgroundPollSeconds.coerceIn(2,60)*1000L
                            if(pending || app.submarine.BackgroundConnection.visible || limit<=4000) {
                                idleInterval=4000L
                                val timeout = when {
                                    pending && links.value[peer.id]?.connected==true -> 150L
                                    current.diskUrl.isEmpty() && typingFor(peer.id) && links.value[peer.id]?.connected==true -> 1_200L
                                    failures>0 -> minOf(30_000L,4_000L shl (failures-1))
                                    else -> 4_000L
                                }
                                withTimeoutOrNull(timeout) {
                                    combine(repo.state,typing,signalWake) { latest,draft,signal ->
                                        val nowTyping = latest.sendTypingStatus && draft?.first == peer.id &&
                                            draft.second > SystemClock.elapsedRealtime()
                                        val typingChanged = current.diskUrl.isEmpty() && nowTyping != wasTyping
                                        val newMessage=latest.outbox!=beforeExchange.outbox && latest.events.any {
                                            it.chatId==peer.id && it.id in latest.outbox && (failures==0 || it.id !in beforeExchange.outbox)
                                        }
                                        newMessage || signal!=signalVersion && callQueue.any { it.first==peer.id } ||
                                            typingChanged || latest.avatar!=beforeExchange.avatar || latest.name!=beforeExchange.name || latest.publishedStatus()!=beforeExchange.publishedStatus()
                                    }.first { it }
                                }
                            } else {
                                withTimeoutOrNull(minOf(limit,idleInterval)) {
                                    combine(app.submarine.BackgroundConnection.visibleState,repo.state,signalWake) { visible,latest,signal ->
                                        visible || signal!=signalVersion || callQueue.any { it.first==peer.id } ||
                                            latest.backgroundPollSeconds!=stateNow.backgroundPollSeconds || latest.outbox!=stateNow.outbox ||
                                            latest.avatar!=beforeExchange.avatar || latest.name!=beforeExchange.name || latest.publishedStatus()!=beforeExchange.publishedStatus()
                                    }.first { it }
                                }
                                idleInterval=minOf(limit,idleInterval*2)
                            }
                        }
                    } }
                }
            }
        }
    }
    @Synchronized fun stop(preserveDirectResume:Boolean=false) {
        disk?.stop(preserveDirectResume)
        running?.cancel(); running = null
        runCatching { server?.close() }; server = null
        sockets.forEach { runCatching { it.close() } }; sockets.clear()
        typing.value = null
        autoRoutes.clear()
        links.update { it.mapValues { LinkState(detail = "Откройте приложение на обоих устройствах") } }
        listener.value = "Остановлен: приложение в фоне"
    }
    private suspend fun listen() = coroutineScope {
        if(BackgroundConnection.directRestrictedNow()) return@coroutineScope
        var bound:SSLServerSocket?=null
        try {
            val socket = repo.identity.context { repo.state.value.peers.map { it.id }.toSet() }.serverSocketFactory.createServerSocket() as SSLServerSocket
            bound=socket
            server = socket
            if(BackgroundConnection.directRestrictedNow()) return@coroutineScope
            socket.reuseAddress = true; socket.needClientAuth = true; socket.enabledProtocols = arrayOf("TLSv1.3")
            socket.soTimeout = 1_000; socket.bind(InetSocketAddress(listenPort))
            listener.value = "Принимаем подключения · порт $listenPort"
            val incomingPermits = Semaphore(4)
            while(isActive && !BackgroundConnection.directRestrictedNow()) {
                val client = try { socket.accept() as SSLSocket } catch (_: SocketTimeoutException) { continue }
                if(BackgroundConnection.directRestrictedNow()) { client.close(); break }
                if(!incomingPermits.tryAcquire()) { client.close(); continue }
                sockets.add(client)
                launch {
                    val deadline = scope.launch { delay(30_000); runCatching { client.close() } }
                    var receivingFrom:String?=null
                    try {
                        client.use {
                            it.soTimeout = 10_000; it.enabledProtocols = arrayOf("TLSv1.3"); it.startHandshake()
                            val peer = authenticatedIdentity(it.session.peerCertificates.map { cert -> cert as X509Certificate })
                            val known=repo.state.value
                            check(!BackgroundConnection.directRestrictedNow() &&
                                known.peers.any { p -> p.id==peer && p.usesConfiguredTls(known.diskUrl.isNotEmpty()) })
                            val packet = codec.decodeFromString<Packet>(readFrame(DataInputStream(it.inputStream)) { bytes,prefix ->
                                if(isLargeDirectAttachmentFrame(bytes,prefix) { id ->
                                        repo.state.value.events.eventById(id)?.let { it.chatId==peer && it.origin==peer }==true
                                    }) {
                                    receivingFrom=peer
                                    incomingLargeAttachments.update { transfers -> transfers+(peer to ((transfers[peer] ?: 0)+1)) }
                                }
                            })
                            val macroRequest=packet.event==null && packet.call==null &&
                                packet.data?.startsWith(MACRO_PUBLICATION_PACKET+":")==true
                            val ack=if(macroRequest) {
                                val encoded=packet.data.orEmpty().substringAfter(':')
                                if(encoded.isNotEmpty() && encoded.length<=512_000) {
                                    repo.receiveMacroPublication(peer,codec.decodeFromString<MacroPublication>(encoded))
                                }
                                null
                            } else repo.receive(peer,packet).acknowledgment
                            val callAck = packet.callWithInvitation()?.let { signal -> receiveSignal(peer,signal) }
                            val state = repo.state.value
                            val directOnly = state.peers.any { p -> p.id == peer && p.diskUrl.isEmpty() }
                            online(peer,packet.typing,packet.event!=null && ack==packet.event.id)
                            writeFrame(DataOutputStream(it.outputStream),codec.encodeToString(Reply(ack = ack,name = state.name,status = state.publishedStatus(),avatar = state.avatar,callAck = callAck,typing = directOnly && typingFor(peer),
                                macros=if(macroRequest) state.macroPublication(peer,repo.identity.id) else null)))
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { /* Do not acknowledge rejected or unpersisted events. */ }
                    finally {
                        receivingFrom?.let { peer ->
                            incomingLargeAttachments.update { transfers ->
                                val remaining=(transfers[peer] ?: 1)-1
                                if(remaining>0) transfers+(peer to remaining) else transfers-peer
                            }
                        }
                        deadline.cancel(); sockets.remove(client); runCatching { client.close() }; incomingPermits.release()
                    }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            if(!BackgroundConnection.directRestrictedNow()) listener.value = "Не удалось открыть порт. Вернитесь в приложение для повтора."
        } finally {
            runCatching { bound?.close() }
            if(server===bound) server=null
        }
    }
    private val sentTintRevision=ConcurrentHashMap<String,Long>()
    private val lastMacroExchange=ConcurrentHashMap<String,Long>()
    private suspend fun exchange(peer: Peer) {
        val state = repo.state.value
        val event = if(callQueue.any { it.first == peer.id && validCallSignal(it.second) }) null else state.events.firstOrNull {
            it.chatId == peer.id && it.id in state.outbox && !(it.attachment!=null && it.isGroupWire("meshLine"))
        }
        val data = event?.attachment?.let { Base64.encodeToString(repo.attachmentBytes(repo.identity.id,it),Base64.NO_WRAP) }
        callQueue.removeIf { !validCallSignal(it.second) }
        val call = callQueue.firstOrNull { it.first == peer.id }?.second
        val statusTime=maxOf(state.statusActivity[repo.identity.id] ?: 0L,if(state.keepOnline) repo.onlineAt else 0L).takeIf { it>0 }
        val tint=state.nickTints[repo.identity.id]?.takeIf { event==null && call==null && sentTintRevision[peer.id]!=it.revision }
        val now=SystemClock.elapsedRealtime()
        val macroRequest=event==null && call==null && tint==null &&
            (lastMacroExchange[peer.id]?.let { now-it>=15_000 } ?: true)
        val packetData=when {
            macroRequest -> MACRO_PUBLICATION_PACKET+":"+state.macroPublication(peer.id,repo.identity.id)
                ?.let { codec.encodeToString(it).takeIf { json -> json.length<=512_000 } }.orEmpty()
            event==null && call?.sharedInvite!=null -> call.sharedInvite.wireData()
            event==null && call==null -> tint?.profileData(statusTime) ?: statusTime?.toString()
            else -> data
        }
        val packet = Packet(name = state.name,status = state.publishedStatus(),event = event,data = packetData,avatar = state.avatar,call = call,
            typing = peer.diskUrl.isEmpty() && typingFor(peer.id))
        val socket = repo.identity.context { setOf(peer.id) }.socketFactory.createSocket() as SSLSocket
        sockets.add(socket)
        val deadline = scope.launch { delay(30_000); runCatching { socket.close() } }
        try { socket.use {
            if(BackgroundConnection.directRestrictedNow()) return
            it.soTimeout = 10_000; it.enabledProtocols = arrayOf("TLSv1.3"); it.connect(InetSocketAddress(peer.host,peer.port),4_000); it.startHandshake()
            writeFrame(DataOutputStream(it.outputStream),codec.encodeToString(packet))
            val reply = codec.decodeFromString<Reply>(readFrame(DataInputStream(it.inputStream)))
            require(reply.version == 1)
            if(macroRequest) lastMacroExchange[peer.id]=now
            if(tint!=null) sentTintRevision[peer.id]=tint.revision
            repo.peerProfile(peer.id,reply.name,reply.status,reply.avatar)
            reply.macros?.let { repo.receiveMacroPublication(peer.id,it) }
            if(event != null && reply.ack == event.id) repo.acknowledge(event,app.submarine.core.MessageRoute.LAN)
            if(call != null && reply.callAck == call.id) callSignalDelivered(peer.id,call.id)
            online(peer.id,reply.typing,event!=null && reply.ack==event.id)
        } } finally { deadline.cancel(); sockets.remove(socket); runCatching { socket.close() } }
    }
}
