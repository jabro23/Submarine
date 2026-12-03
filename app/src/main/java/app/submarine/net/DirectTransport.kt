package app.submarine.net

import android.util.Base64
import app.submarine.core.*
import app.submarine.data.Repository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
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

data class LinkState(val connected: Boolean = false, val detail: String = "Ожидаем соединение")

/** Foreground-only direct TLS transport. No central service and no implicit trust on first use. */
class DirectTransport(private val repo: Repository) {
    // Short-lived call signaling only. Never replay a ringing invitation from the message outbox.
    var disk: DiskTransport? = null
    fun acceptCloudSignal(peer: String,signal: CallSignal) { receiveSignal(peer,signal) }
    var onCallSignal: ((String,CallSignal)->Unit)? = null
    private val callQueue = java.util.concurrent.CopyOnWriteArrayList<Pair<String,CallSignal>>()
    private val signalWake=MutableStateFlow(0L)
    private val receivedSignals = java.util.concurrent.ConcurrentHashMap<String,Long>()
    fun signal(peer: String,signal: CallSignal) {
        if(repo.state.value.peers.any { it.id == peer && it.diskUrl.isNotEmpty() }) { checkNotNull(disk) { "Транспорт Диска ещё не готов" }.signal(peer,signal); return }
        check(repo.state.value.peers.any { it.id == peer })
        require(validCallSignal(signal))
        callQueue.removeIf { !validCallSignal(it.second) }
        check(callQueue.size < 256) { "Очередь вызова заполнена" }
        callQueue.add(peer to signal)
        signalWake.update { it+1 }
    }
    fun discardCall(peer: String,id: String) { disk?.discardCall(peer,id); callQueue.removeIf { it.first == peer && it.second.callId == id } }
    private fun receiveSignal(peer: String,signal: CallSignal): String? {
        if(!validCallSignal(signal)) return null
        receivedSignals.entries.removeIf { it.value < System.currentTimeMillis()-CALL_SIGNAL_TTL_MS }
        if(receivedSignals.putIfAbsent(signal.id,signal.createdAt) == null && repo.state.value.callsEnabled) onCallSignal?.invoke(peer,signal)
        return signal.id
    }
    val links = MutableStateFlow<Map<String, LinkState>>(emptyMap())
    val listener = MutableStateFlow("Остановлен")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var running: Job? = null
    private var server: SSLServerSocket? = null
    private val sockets = ConcurrentHashMap.newKeySet<SSLSocket>()
    private val permits = Semaphore(4)
    private fun online(peer: String) {
        links.update { it + (peer to LinkState(connected = true, detail = "TLS 1.3 · ключ проверен")) }
    }
    @Synchronized fun start() {
        if(running?.isActive == true || !repo.ready.value) return
        disk?.start()
        running = scope.launch {
            supervisorScope {
                var listenerJob: Job? = null
                val peers = mutableMapOf<String,Job>()
                repo.state.collect { state ->
                    val legacy = state.peers.any { it.diskUrl.isEmpty() }
                    if(legacy && listenerJob?.isActive != true) listenerJob = launch { listen() }
                    if(!legacy && listenerJob != null) { listenerJob?.cancel(); listenerJob = null; runCatching { server?.close() }; server = null }

                    state.peers.filter { it.diskUrl.isEmpty() }.forEach { peer -> if(peers[peer.id]?.isActive != true) peers[peer.id] = launch {
                        var idleInterval=4000L
                        while(isActive) {
                            val current = repo.state.value.peers.find { it.id == peer.id && it.diskUrl.isEmpty() } ?: break
                            val beforeExchange=repo.state.value
                            try { permits.withPermit { exchange(current) } }
                            catch (e: CancellationException) { throw e }
                            catch (e: Exception) { links.update { it + (peer.id to LinkState(detail = if(e is javax.net.ssl.SSLException) "Не удалось подтвердить ключ. Обменяйтесь приглашениями." else "Нет прямого маршрута. Очередь сохранена.")) } }
                            val pending = callQueue.any { it.first == peer.id } || repo.state.value.events.any { it.chatId == peer.id && it.id in repo.state.value.outbox }
                            val stateNow=repo.state.value
                            val limit=stateNow.backgroundPollSeconds.coerceIn(2,60)*1000L
                            if(pending || app.submarine.BackgroundConnection.visible || limit<=4000) {
                                idleInterval=4000L
                                withTimeoutOrNull(if(pending && links.value[peer.id]?.connected==true) 150L else 4000L) {
                                    repo.state.first { it.avatar!=beforeExchange.avatar || it.name!=beforeExchange.name || it.status!=beforeExchange.status }
                                }
                            } else {
                                val signalVersion=signalWake.value
                                withTimeoutOrNull(minOf(limit,idleInterval)) {
                                    combine(app.submarine.BackgroundConnection.visibleState,repo.state,signalWake) { visible,latest,signal ->
                                        visible || signal!=signalVersion || callQueue.any { it.first==peer.id } ||
                                            latest.backgroundPollSeconds!=stateNow.backgroundPollSeconds || latest.outbox!=stateNow.outbox ||
                                            latest.avatar!=beforeExchange.avatar || latest.name!=beforeExchange.name || latest.status!=beforeExchange.status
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
    @Synchronized fun stop() {
        disk?.stop()
        running?.cancel(); running = null
        runCatching { server?.close() }; server = null
        sockets.forEach { runCatching { it.close() } }; sockets.clear()
        links.update { it.mapValues { LinkState(detail = "Откройте приложение на обоих устройствах") } }
        listener.value = "Остановлен: приложение в фоне"
    }
    private suspend fun listen() = coroutineScope {
        try {
            val socket = repo.identity.context { repo.state.value.peers.map { it.id }.toSet() }.serverSocketFactory.createServerSocket() as SSLServerSocket
            server = socket
            socket.reuseAddress = true; socket.needClientAuth = true; socket.enabledProtocols = arrayOf("TLSv1.3")
            socket.soTimeout = 1_000; socket.bind(InetSocketAddress(DEFAULT_PORT))
            listener.value = "Принимаем подключения · порт $DEFAULT_PORT"
            val incomingPermits = Semaphore(4)
            while(isActive) {
                val client = try { socket.accept() as SSLSocket } catch (_: SocketTimeoutException) { continue }
                if(!incomingPermits.tryAcquire()) { client.close(); continue }
                sockets.add(client)
                launch {
                    val deadline = scope.launch { delay(30_000); runCatching { client.close() } }
                    try {
                        client.use {
                            it.soTimeout = 10_000; it.enabledProtocols = arrayOf("TLSv1.3"); it.startHandshake()
                            val peer = authenticatedIdentity(it.session.peerCertificates.map { cert -> cert as X509Certificate })
                            check(repo.state.value.peers.any { p -> p.id == peer })
                            val packet = transportCodec.decodeFromString<Packet>(readFrame(DataInputStream(it.inputStream)))
                            val ack = repo.receive(peer,packet)
                            val callAck = packet.callWithInvitation()?.let { signal -> receiveSignal(peer,signal) }
                            online(peer)
                            val state = repo.state.value
                            writeFrame(DataOutputStream(it.outputStream),codec.encodeToString(Reply(ack = ack,name = state.name,status = state.status,avatar = state.avatar,callAck = callAck)))
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { /* Do not acknowledge rejected or unpersisted events. */ }
                    finally { deadline.cancel(); sockets.remove(client); runCatching { client.close() }; incomingPermits.release() }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { listener.value = "Не удалось открыть порт. Вернитесь в приложение для повтора." }
    }
    private val sentTintRevision=ConcurrentHashMap<String,Long>()
    private suspend fun exchange(peer: Peer) {
        val state = repo.state.value
        val event = if(callQueue.any { it.first == peer.id && validCallSignal(it.second) }) null else state.events.firstOrNull { it.chatId == peer.id && it.id in state.outbox }
        val data = event?.attachment?.let { Base64.encodeToString(repo.attachmentBytes(repo.identity.id,it),Base64.NO_WRAP) }
        callQueue.removeIf { !validCallSignal(it.second) }
        val call = callQueue.firstOrNull { it.first == peer.id }?.second
        val statusTime=maxOf(state.statusActivity[repo.identity.id] ?: 0L,if(state.keepOnline) repo.onlineAt else 0L).takeIf { it>0 }
        val tint=state.nickTints[repo.identity.id]?.takeIf { event==null && call==null && sentTintRevision[peer.id]!=it.revision }
        val packetData=if(event==null && call?.sharedInvite!=null) call.sharedInvite.wireData() else if(event==null && call==null) tint?.profileData(statusTime) ?: statusTime?.toString() else data
        val packet = Packet(name = state.name,status = state.status,event = event,data = packetData,avatar = state.avatar,call = call)
        val socket = repo.identity.context { setOf(peer.id) }.socketFactory.createSocket() as SSLSocket
        sockets.add(socket)
        val deadline = scope.launch { delay(30_000); runCatching { socket.close() } }
        try { socket.use {
            it.soTimeout = 10_000; it.enabledProtocols = arrayOf("TLSv1.3"); it.connect(InetSocketAddress(peer.host,peer.port),4_000); it.startHandshake()
            writeFrame(DataOutputStream(it.outputStream),codec.encodeToString(packet))
            val reply = transportCodec.decodeFromString<Reply>(readFrame(DataInputStream(it.inputStream)))
            require(reply.version == 1)
            if(tint!=null) sentTintRevision[peer.id]=tint.revision
            repo.peerProfile(peer.id,reply.name,reply.status,reply.avatar)
            if(event != null && reply.ack == event.id) repo.acknowledge(event)
            if(call != null && reply.callAck == call.id) callQueue.removeIf { it.second.id == call.id }
            online(peer.id)
        } } finally { deadline.cancel(); sockets.remove(socket); runCatching { socket.close() } }
    }
}
