@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
package app.submarine.net

import app.submarine.R.string as LocalizedStrings
import android.content.Context
import android.util.Base64
import app.submarine.core.*
import app.submarine.data.EncryptedFiles
import app.submarine.data.Repository
import app.submarine.push.PAIR_REQUEST_FILE
import app.submarine.push.PAIR_REPLY_FILE
import app.submarine.push.PairingReplyPoll
import app.submarine.push.pairingFileKind
import app.submarine.push.pairingMetadataFile
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.EncodeDefault
import java.time.OffsetDateTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

private const val LIVE_PROFILE="00000000-0000-0000-0000-000000000000.bin"
internal const val MACRO_VALUES_FILE="macro-values.bin"
private const val DISK_BATCH_EVENTS=24
private const val DISK_BATCH_ACKS=48
private const val DISK_BATCH_TEXT_BYTES=13_000
private const val DISK_BATCH_LEASE_MS=30*60_000L
private const val DISK_ACK_RETRY_MS=120_000L
private const val SHARED_FEED_FOLDER="group-feed"
private const val SHARED_FEED_POLL_MS=4_000L
private const val SHARED_FEED_IDLE_POLL_MS=30_000L
internal const val DISK_CAPABILITIES_PREFIX="capabilities-"
private const val PUSH_CAPABILITY_DATA="submarine-push-v2/"

private fun isPairingFile(name:String)=pairingFileKind(name)!=null
private fun isDirectDiskHandshakeFile(name:String)=
    name==INTERNET_SIGNAL_FILE || name==INTERNET_PROBE_FILE || name==INTERNET_PROOF_FILE
internal fun isDiskControlFile(name:String):Boolean =
    name==MACRO_VALUES_FILE || name==YGG_CAPABILITY_FILE || isPairingFile(name) || isDirectDiskHandshakeFile(name)

internal fun prioritizedDiskReceiveBatch(ordered:List<String>,limit:Int):List<String> {
    val calls=ordered.takeWhile { it.startsWith("call-") }
    val remaining=ordered.drop(calls.size)
    val firstText=remaining.firstOrNull()?.takeUnless { isDiskControlFile(it) || it.startsWith("ack-") || it.startsWith("00000000-") }
    val directControls=remaining.filter { isDirectDiskHandshakeFile(it) || it==YGG_CAPABILITY_FILE }
        .sortedBy { when(it) { INTERNET_SIGNAL_FILE -> 0; INTERNET_PROOF_FILE -> 1; INTERNET_PROBE_FILE -> 2; else -> 3 } }.take(2)
    val yggControl=remaining.filter { it==YGG_CAPABILITY_FILE }
    val pairingControls=remaining.filter(::isPairingFile)
    return (calls+listOfNotNull(firstText)+directControls+yggControl+pairingControls+remaining).distinct().take(limit)
}
private fun recentDiskPublication(modified:String,cutoff:Long):Boolean =
    runCatching { OffsetDateTime.parse(modified).toInstant().toEpochMilli()>=cutoff }.getOrDefault(false)

internal fun historyPacketTime(name:String,modified:String,cutoff:Long):Long? {
    if(cutoff<=0 || isPairingFile(name) || name==MACRO_VALUES_FILE || name==INTERNET_SIGNAL_FILE || name.startsWith("call-") || name.startsWith("ack-") ||
        name.startsWith("00000000-") || name.startsWith(DISK_CAPABILITIES_PREFIX)) return null
    val time=runCatching { OffsetDateTime.parse(modified).toInstant().toEpochMilli() }.getOrNull()
    return time?.takeIf { it in 1..cutoff }
}

internal data class HistoryRestoreProgress(
    val running:Boolean=true,
    val imported:Int=0,
    val totalPackets:Int?=null,
    val processedPackets:Int=0,
    val partial:Boolean=false,
    val needsSignIn:Boolean=false
)

internal fun currentCloudProfileFiles(names:List<String>,modified:Map<String,String>):Set<String> {
    val snapshot=names.firstOrNull { it!=LIVE_PROFILE && it.startsWith("00000000-") }
    val snapshotTime=snapshot?.let { modified[it] }.orEmpty()
    val liveTime=modified[LIVE_PROFILE].orEmpty()
    val liveSuperseded=snapshotTime.isNotEmpty() && liveTime.isNotEmpty() && snapshotTime>=liveTime
    return setOfNotNull(snapshot,LIVE_PROFILE.takeIf { it in names && !liveSuperseded })
}

@Serializable private data class CloudPayload(val packet: Packet? = null,val ack: String? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val internet:InternetSignal?=null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val directReadiness:DirectReadiness?=null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val groupBlob:GroupBlobKey?=null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val batchCap:Boolean=false,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val batchHelloAt:Long=0L,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val packets:List<Packet> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) val acks:List<String> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) val regularSmallFiles:Boolean?=null)
@Serializable private data class GroupBlobUpload(val key:GroupBlobKey,val uploaded:Boolean=false,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val ciphertextHash:String="", @EncodeDefault(EncodeDefault.Mode.NEVER) val checkedAt:Long=0)
@Serializable private data class SharedFeedUpload(val events:Set<String>,val post:SharedGroupPost)
@Serializable private data class CloudProgress(val uploaded: Set<String> = emptySet(),val received: Set<String> = emptySet(),val pendingAcks: Map<String,String> = emptyMap(),val purgedAttachments:Set<String> = emptySet(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) val batchFallback:Map<String,Long> = emptyMap(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) val retryAttempts:Map<String,Int> = emptyMap(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) val sharedFeedPublished:Map<String,Set<String>> = emptyMap(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) val sharedFeedScannedAt:Map<String,Long> = emptyMap(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) val fallbackPublished:Set<String> = emptySet(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) val binarySmallPublished:Set<String> = emptySet())

/** Each account writes only app:/submarine-*; readers receive ciphertext through public links. */
class DiskTransport internal constructor(
    private val context: Context,private val repo: Repository,private val direct: DirectTransport,mailbox: DiskMailbox?,
    private val ackClock:()->Long = System::currentTimeMillis
) {
    constructor(context: Context,repo: Repository,direct: DirectTransport) : this(context,repo,direct,null)

    private val account=YandexAccount(context)
    private val api = DiskApi(account)
    private val mailbox = mailbox ?: api
    private val pushRelay get()=(context.applicationContext as? app.submarine.SubmarineApp)?.pushRelay
    private val pushPairing get()=(context.applicationContext as? app.submarine.SubmarineApp)?.pushPairing
    internal fun wakePairing() { wake.trySend(Unit) }
    private val files = EncryptedFiles(context)
    private val mutex = Mutex()
    private val receiveMutex = Mutex()
    private val sharedReceiveMutex = Mutex()
    private val quotaMutex = Mutex()
    private val macroMutex = Mutex()
    private val groupBlobRootMutex=Mutex()
    private val groupBlobLocks=List(16) { Mutex() }
    private val attachmentUploads=Semaphore(2)
    private val attachmentDownloads=Semaphore(1)
    private var groupBlobRoot:String?=null
    private val macroSchedule = MacroRefreshSchedule()
    private val batchCapUntil=ConcurrentHashMap<String,Long>()
    private val pendingBatchHello=ConcurrentHashMap.newKeySet<String>()
    private val batchHelloAttempt=ConcurrentHashMap<String,Long>()
    private val batchHelloSent=ConcurrentHashMap<String,Long>()
    private val diskQuota=MutableStateFlow(DiskQuotaStatus())
    val quotaStatus=diskQuota.asStateFlow()
    @Volatile private var lastAppDiskUsage:Long=0
    private val progressLock = Any()
    private val receipts=DiskReceipts(context)
    private val archiveMutex=Mutex()
    private val historyArchive=DiskHistoryArchive(repo,api,receipts)
    internal val attachmentArchive by lazy {
        AttachmentArchiveStore(YandexAttachmentArchiveStorage(api,mayTransfer={ !callHandshakeInProgress() },
            mayUpload={ attachmentMaintenanceIdle() && !attachmentDiskPressure() }),
            { name,bytes -> repo.cloudCrypto.encryptHistory(name,bytes) },
            { name,bytes -> repo.cloudCrypto.decryptHistory(name,bytes) })
    }
    internal suspend fun attachmentArchiveAvailable():Boolean =
        repo.ready.value && repo.state.value.diskPath.isNotEmpty() && attachmentMaintenanceIdle() &&
            context.getSystemService(android.net.ConnectivityManager::class.java)?.activeNetwork!=null &&
            api.rateLimitRemainingMillis()==0L && account.isSignedIn()
    private fun attachmentMaintenanceIdle():Boolean {
        if(callHandshakeInProgress()) return false
        val call=(context.applicationContext as? app.submarine.SubmarineApp)
            ?.takeIf { !app.submarine.BuildConfig.GROUP_BOT && it.repository===repo }?.calls?.state?.value
        if(call?.phase==CallPhase.ACTIVE) return false
        val state=repo.state.value
        val recent=System.currentTimeMillis()-90_000L
        return state.outbox.none { (state.events.eventById(it)?.timestamp ?: 0L)>=recent }
    }
    internal fun attachmentDiskPressure():Boolean {
        val policy=repo.state.value.attachmentStoragePolicy
        val status=diskQuota.value
        return status.knownFull || policy.diskPressure(lastAppDiskUsage,status.quota?.free ?: Long.MAX_VALUE)
    }
    private val scope = CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val internetSignals=java.util.concurrent.ConcurrentHashMap<String,InternetSignal>()
    private val internetProbes=ConcurrentHashMap<String,DirectReadiness>()
    private val internetProofRequests=ConcurrentHashMap<String,DirectReadiness>()
    private val internetRetryAt=ConcurrentHashMap<String,Long>()
    private val directControlLocks=List(16) { Mutex() }
    private val directReadLocks=List(16) { Mutex() }
    private val lastFocusedControlScan=ConcurrentHashMap<String,Long>()
    private val internet=if(app.submarine.BuildConfig.GROUP_BOT) null else InternetMessages(context,repo,announce={ peer,signal ->
        if(!app.submarine.BackgroundConnection.directRestrictedNow()) {
            internetSignals[peer]=signal
            wake.trySend(Unit)
        }
    },probePeer={ peer,probe ->
        internetProbes[peer]=probe
        wake.trySend(Unit)
    },online=direct::internetLink,connecting=direct::internetConnecting,callOffer=direct::acceptCloudSignal,reportRoute=direct::internetRoute,onGroupDiskReady=::wakeForGroupDiskNotice,
        allowProbe={ peer -> !callHandshakeInProgress() &&
            (repo.state.value.directMessagePriority!=DirectMessagePriority.YGGDRASIL || !direct.yggdrasil.hasActiveRoute(peer)) },
        claims=direct.messageClaims,reportDeliveryFailure=direct::internetDeliveryFailed,
        probeAlternative={ peer -> repo.state.value.directMessagePriority==DirectMessagePriority.AUTO && direct.yggdrasil.hasActiveRoute(peer) })
    private val rtcInTransit=internet?.inTransit ?: MutableStateFlow(emptySet())
    internal val directInTransit=combine(rtcInTransit,direct.yggdrasil.attachmentsInTransit) { rtc,ygg -> rtc+ygg }
        .stateIn(scope,SharingStarted.Eagerly,emptySet())
    internal val yggAttachmentsSent=direct.yggdrasil.attachmentsSent
    internal val directProbing=internet?.probingPeers ?: flowOf(emptySet())
    @Volatile private var freshPacketUntil=0L
    private val readingPackets=java.util.concurrent.atomic.AtomicInteger()
    internal fun needsDrain():Boolean {
        val state=repo.state.value
        return repo.preparingOutgoing || freshPacketUntil>android.os.SystemClock.elapsedRealtime() || readingPackets.get()>0 || diskInTransit.value.isNotEmpty() || directInTransit.value.isNotEmpty() ||
            (progress?.pendingAcks?.isNotEmpty()==true) || state.outbox.any { it !in uploaded.value }
    }
    private val sendingToDisk=MutableStateFlow<Set<String>>(emptySet())
    internal val diskInTransit=sendingToDisk.asStateFlow()
    private val transferProgress=MutableStateFlow<Map<String,Float>>(emptyMap())
    internal val attachmentProgress=transferProgress.asStateFlow()
    @Volatile private var focusedInternetPeer:String?=null
    @Volatile private var focusedInternetSince=0L
    private val yggAdvertised=ConcurrentHashMap<String,Pair<String,Long>>()
    @Volatile private var focusedGroup:String?=null
    private val sharedReceiveWake=Channel<Unit>(Channel.CONFLATED)

    private val attachmentNoticePeers=ConcurrentHashMap.newKeySet<String>()

    internal fun wakeForGroupDiskNotice(peer:String) {
        attachmentNoticePeers.add(peer)
        receiveWake.trySend(Unit)
    }

    internal fun focusGroup(group:String?) {
        if(focusedGroup==group) return
        focusedGroup=group
        if(group==null) return
        val state=repo.state.value
        state.groups.firstOrNull { it.id==group }?.members?.forEach { nextSharedFeedPoll.remove(it) }
        wake.trySend(Unit)
        receiveWake.trySend(Unit)
        sharedReceiveWake.trySend(Unit)
    }

    private fun focusedGroupMembers(state:VaultState)=
        state.groups.firstOrNull { it.id==focusedGroup && !it.closed && !it.invited }?.members.orEmpty()
    internal fun focusInternetChat(peer:String?) {
        if(focusedInternetPeer!=peer) {
            focusedInternetPeer=peer
            focusedInternetSince=android.os.SystemClock.elapsedRealtime()
            if(peer!=null) { wake.trySend(Unit); receiveWake.trySend(Unit) }
        }
        internet?.focus(peer)
    }
    internal fun isAttachmentChatActive(chat:String)=focusedInternetPeer==chat || focusedGroup==chat
    internal fun inspectInternetChat(peer:String) { internet?.inspect(peer) }
    internal fun noteInternetTyping(peer:String,active:Boolean) { internet?.typing(peer,active) }
    internal fun cancelPendingInternetAfterCall(peer:String) {
        internet?.cancelPendingAfterCall(peer)
        internetProbes.remove(peer)
        internetProofRequests.remove(peer)
        internetSignals.remove(peer)
    }
    private var job: Job? = null
    @Volatile private var progress: CloudProgress? = null
    private val signalQueue = CopyOnWriteArrayList<Pair<String,CallSignal>>()
    private val directOffers=ConcurrentHashMap<Pair<String,String>,Job>()
    private val packetFailures = ConcurrentHashMap<String,Int>()
    private data class IncomingScan(val url:String,val lastWall:Long,val fullAt:Long,val files:Map<String,String>)
    private val incomingScans=ConcurrentHashMap<String,IncomingScan>()
    @Volatile private var smallFileRetryAt=0L
    @Volatile private var binaryDownloadRetryAt=0L
    private val regularSmallFilePeers=ConcurrentHashMap<String,Pair<Boolean,Long>>()
    private val packetRetryAfter = ConcurrentHashMap<String,Long>()
    private val nextAckRetry=ConcurrentHashMap<String,Long>()
    private val retryAfter = ConcurrentHashMap<String,Long>()
    private val failures = ConcurrentHashMap<String,Int>()
    private val profileUploaded = java.util.concurrent.ConcurrentHashMap<String,String>()
    private val tintUploaded = java.util.concurrent.ConcurrentHashMap<String,Long>()
    private val sentOnline=java.util.concurrent.ConcurrentHashMap<String,Long>()
    private val profileJobs = java.util.concurrent.ConcurrentHashMap<String,Job>()
    private val profileLocks = java.util.concurrent.ConcurrentHashMap<String,Mutex>()
    private val profileRetryAt = java.util.concurrent.ConcurrentHashMap<String,Long>()
    private val liveProfileModified=ConcurrentHashMap<String,String>()
    private val profileReadAt = ConcurrentHashMap<String,Long>()
    private val macroRead=ConcurrentHashMap<String,Pair<String,Long>>()
    private val macroUploaded=java.util.concurrent.ConcurrentHashMap<String,MacroPublication>()
    private val knownRoots = ConcurrentHashMap.newKeySet<String>()
    private val attachmentRetry = java.util.concurrent.ConcurrentHashMap<String,Long>()
    private val attachmentJobs = java.util.concurrent.ConcurrentHashMap<String,Job>()
    private val attachmentDirectFallback=ConcurrentHashMap<String,Long>()
    private val attachmentFailedRoutes=ConcurrentHashMap<String,Pair<String?,String?>>()
    private val receiptRepairNext=ConcurrentHashMap<String,Long>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val receiveWake = Channel<Unit>(Channel.CONFLATED)
    internal fun networkChanged() {
        wake.trySend(Unit)
        receiveWake.trySend(Unit)
    }
    private val sendErrors = java.util.concurrent.ConcurrentHashMap<String,String>()
    private val historyRestore = MutableStateFlow<HistoryRestoreProgress?>(null)
    internal val historyRestoreProgress=historyRestore.asStateFlow()

    @Synchronized internal fun restoreAvailableHistory(contacts:Set<String>) {
        if(historyRestore.value?.running==true) return
        historyRestore.value=HistoryRestoreProgress()
        scope.launch {
            try {
                check(repo.ready.value && repo.state.value.diskUrl.isNotEmpty())
                repo.selectDiskHistoryContacts(contacts)
                if(!account.isSignedIn()) {
                    historyRestore.value=HistoryRestoreProgress(running=false,needsSignIn=true)
                    return@launch
                }
                val inventory=linkedMapOf<Peer,Map<String,String>>()
                var incompleteInventory=false
                val path=repo.state.value.diskPath
                loadProgress()
                for(peer in repo.state.value.peers.filter { it.id in contacts && it.diskUrl.isNotEmpty() }) {
                    try {
                        val cutoff=repo.state.value.diskHistoryContacts.getValue(peer.id)
                        val files=listIncoming(peer)
                        val recorded=receipts.recordedNames(peer.id,files.keys)
                        inventory[peer]=files.filter { (name,time) ->
                            name !in recorded && historyPacketTime(name,time,cutoff)!=null
                        }
                    } catch(e: CancellationException) {
                        throw e
                    } catch(_: Exception) {
                        incompleteInventory=true
                    }
                }
                val archive=try { historyArchive.inventory(path,contacts) }
                catch(e:CancellationException) { throw e }
                catch(_:Exception) { incompleteInventory=true; emptyMap() }
                historyRestore.value=historyRestore.value?.copy(totalPackets=inventory.values.sumOf { it.size }+archive.size)
                var archivedPackets=0
                for((name,peer) in archive) {
                    try {
                        val restored=archiveMutex.withLock {
                            val state=repo.state.value
                            check(state.diskPath==path)
                            historyArchive.restore(path,peer,name,state.diskHistoryContacts.getValue(peer))
                        }
                        archivedPackets++
                        historyRestore.value=historyRestore.value?.let {
                            it.copy(imported=it.imported+restored,processedPackets=it.processedPackets+1)
                        }
                    } catch(e:CancellationException) { throw e }
                    catch(_:Exception) { incompleteInventory=true }
                }
                var previousRemaining=Int.MAX_VALUE
                while(isActive) {
                    var partial=incompleteInventory
                    for((peer,files) in inventory) {
                        receiveMutex.withLock {
                            try {
                                receivePeer(peer,inventory=files) { newMessage ->
                                    historyRestore.value=historyRestore.value?.let {
                                        it.copy(processedPackets=it.processedPackets+1,
                                            imported=it.imported+if(newMessage) 1 else 0)
                                    }
                                }
                            } catch(e: CancellationException) {
                                throw e
                            } catch(_: Exception) {
                                partial=true
                            }
                        }
                    }
                    val remaining=receiveMutex.withLock {
                        inventory.entries.sumOf { (peer,files) ->
                            files.size-receipts.recordedNames(peer.id,files.keys).size
                        }
                    }
                    historyRestore.value=historyRestore.value?.let { report ->
                        report.copy(processedPackets=maxOf(report.processedPackets,
                            (report.totalPackets ?: 0)-archive.size+archivedPackets-remaining))
                    }
                    if(remaining==0 || remaining>=previousRemaining || api.rateLimitRemainingMillis()>0) {
                        val incomplete=partial || remaining>0
                        if(!incomplete) repo.completeDiskHistoryRestore()
                        historyRestore.value=historyRestore.value?.copy(running=false,partial=incomplete)
                        break
                    }
                    previousRemaining=remaining
                    yield()
                }
            } catch(e: CancellationException) {
                throw e
            } catch(_: Exception) {
                historyRestore.value=historyRestore.value?.copy(running=false,partial=true)
            }
        }
    }
    internal data class QueueSnapshot(
        val acknowledgements: Map<String, Int>,
        val signals: Map<String, Int>,
        val profiles: List<String>,
        val attachments: Set<String>,
        val errors: Map<String, String>
    )

    internal fun queueSnapshot() = QueueSnapshot(
        synchronized(progressLock) {
            progress?.pendingAcks?.keys.orEmpty().groupingBy { it.substringBefore(':') }.eachCount()
        },
        signalQueue.filter { validCallSignal(it.second) }.groupingBy { it.first }.eachCount(),
        profileJobs.filterValues { it.isActive }.keys.sorted(),
        attachmentJobs.filterValues { it.isActive }.keys.toSet(),
        HashMap(sendErrors)
    )
    suspend fun retryEvent(id:String) = mutex.withLock {
        val event=repo.state.value.events.find { it.id==id } ?: return@withLock
        attachmentDirectFallback.remove(id);attachmentFailedRoutes.remove(id);attachmentRetry.remove(id); retryAfter.remove(event.chatId); wake.trySend(Unit)
    }
    suspend fun cancelEvent(id:String) = mutex.withLock {
        val event=repo.state.value.events.find { it.id==id } ?: return@withLock
        if(id in directInTransit.value || id in uploaded.value || transferProgress.value[id]==ATTACHMENT_BYTES_SENT) return@withLock
        attachmentJobs.remove(event.chatId+":"+id)?.cancel()
        if(id !in uploaded.value) repo.cancelOutgoing(id)
        attachmentRetry.remove(id); sendErrors.remove(id)
        wake.trySend(Unit)
    }
    internal suspend fun cancelGroupAttachment(group:String,line:String) = mutex.withLock {
        val state=repo.state.value
        val ids=groupLinePackets(state.events,group,repo.identity.id)[line].orEmpty()
        fun canCancel()=ids.isNotEmpty() && ids.all { id ->
            id in repo.state.value.outbox && id !in uploaded.value && id !in directInTransit.value &&
                transferProgress.value[id]!=ATTACHMENT_BYTES_SENT
        }
        if(!canCancel()) return@withLock
        state.events.filter { it.id in ids }.forEach { attachmentJobs.remove(it.chatId+":"+it.id)?.cancel() }
        if(canCancel()) repo.cancelGroupAttachment(group,line,ids.toSet())
        ids.forEach { attachmentRetry.remove(it); sendErrors.remove(it) }
        wake.trySend(Unit)
    }
    val uploaded = MutableStateFlow<Set<String>>(emptySet())
    val status = MutableStateFlow("Подготовьте Диск для обмена")
    fun restoreStatus() { loadProgress(); status.value = if(repo.state.value.diskUrl.isNotEmpty()) "Обмен через Диск настроен" else "Диск ещё не подготовлен" }
    private fun pair(sender: String,recipient: String) = "c-"+digest("$sender:$recipient".toByteArray()).take(32)
    suspend fun prepare(): String = mutex.withLock {
        withContext(Dispatchers.IO) {
            val path = repo.state.value.diskPath.ifEmpty { "app:/submarine-${newId()}" }
            // Save the random path before the network call so retry never creates orphan folders.
            if(repo.state.value.diskPath.isEmpty()) repo.configureDisk(path,"")
            api.mkdir(path)
            val url = api.publish(path)
            repo.cloudCrypto.publicKey()
            repo.configureDisk(path,url)
            status.value = "Диск готов. Обменяйтесь новыми приглашениями на обоих телефонах."
            status.value
        }
    }
    suspend fun checkPrepared(): String = mutex.withLock { withContext(Dispatchers.IO) {
        api.api("GET","/resources",mapOf("path" to "app:/","fields" to "type"))
        val path = repo.state.value.diskPath
        check(path.isNotEmpty()) { context.getString(LocalizedStrings.ui_yandex_disk_is_connected_the_exchange_folder) }
        val resource = try { api.api("GET","/resources",mapOf("path" to path,"fields" to "type,public_url")) } catch(e: IllegalStateException) {
            if(e is DiskHttpException && e.status == 404) {
                error(if(repo.state.value.diskUrl.isNotEmpty())
                    context.getString(LocalizedStrings.ui_the_saved_folder_was_not_found_check)
                else context.getString(LocalizedStrings.ui_yandex_disk_is_connected_but_the_exchange))
            }
            throw e
        }
        check(resource.optString("type") == "dir") { "Путь обмена не является папкой" }
        val url = resource.optString("public_url")
        if(!validPublicDiskUrl(url)) {
            repo.configureDisk(path,"")
            error(context.getString(LocalizedStrings.ui_the_folder_exists_but_is_not_shared))
        }
        repo.configureDisk(path,url)
        wake.trySend(Unit)
        status.value = context.getString(LocalizedStrings.ui_yandex_disk_access_and_exchange_folder_confirmed)
        status.value
    } }
    suspend fun deletePrepared(): String = mutex.withLock { receiveMutex.withLock { withContext(Dispatchers.IO) {
        val path = repo.state.value.diskPath
        check(path.matches(Regex("app:/submarine-[a-f0-9-]{36}"))) { "Нет подготовленной папки Submarine" }
        profileJobs.values.toList().forEach { it.cancelAndJoin() }; profileJobs.clear()
        attachmentJobs.values.toList().forEach { it.cancelAndJoin() }; attachmentJobs.clear()
        archiveMutex.withLock {
            historyArchive.delete(path)
            api.remove(path)
            repo.configureDisk("","")
            receipts.clear()
        }
        knownRoots.clear(); sentOnline.clear(); liveProfileModified.clear(); profileReadAt.clear(); macroRead.clear(); macroUploaded.clear(); attachmentRetry.clear();attachmentDirectFallback.clear();attachmentFailedRoutes.clear();receiptRepairNext.clear()
        profileUploaded.clear(); tintUploaded.clear()
        directOffers.values.forEach { it.cancel() }
        directOffers.clear()
        signalQueue.clear(); retryAfter.clear(); failures.clear()
        internetProbes.clear(); internetProofRequests.clear(); regularSmallFilePeers.clear(); binaryDownloadRetryAt=0L
        updateProgress { CloudProgress() }
        sharedFeedBacklog.clear(); sharedFeedRecentScans.clear(); nextSharedFeedPoll.clear(); sharedFeedPollInterval.clear(); incomingScans.clear()
        status.value = "Папка Submarine удалена с Диска. Локальная история сохранена. Старые приглашения больше не работают."
        status.value
    } } }
    suspend fun removeContact(id: String,history: Boolean) = mutex.withLock { receiveMutex.withLock {
        profileJobs.remove(id)?.cancelAndJoin()
        tintUploaded.remove(id)
        sentOnline.remove(id)
        liveProfileModified.remove(id)
        macroRead.keys.removeAll { it.startsWith("$id:") }
        macroUploaded.remove(id)
        internetSignals.remove(id)
        internetProbes.remove(id)
        internetProofRequests.remove(id)
        internetRetryAt.remove(id)
        profileUploaded.remove(id)
        attachmentJobs.filterKeys { it.startsWith(id+":") }.values.forEach { it.cancelAndJoin() }
        signalQueue.removeIf { it.first == id }
        directOffers.keys.filter { it.first==id }.forEach { directOffers.remove(it)?.cancel() }
        val ids = repo.state.value.events.filter { it.chatId == id }.map { it.id }.toSet()
        repo.removePeer(id,history)
        updateProgress { it.copy(uploaded = it.uploaded-ids,pendingAcks = it.pendingAcks.filterKeys { key -> !key.startsWith(id+":") }) }
    } }
    fun signal(peer: String,signal: CallSignal) {
        val directLink=internet
        if(signal.kind==CallSignalKind.OFFER && !app.submarine.BackgroundConnection.directRestrictedNow() &&
            directLink!=null && directOffers.size<32 &&
            direct.links.value[peer]?.connected==true) {
            val key=peer to signal.callId
            val offer=scope.launch(start=CoroutineStart.LAZY) {
                try {
                    if(directLink.dispatchCallOffer(peer,signal)) direct.callSignalDelivered(peer,signal.id)
                    else if(validCallSignal(signal)) {
                        ensureActive()
                        if(!enqueueSignal(peer,signal)) app.submarine.Diagnostics.warning { "call: Disk signaling queue full" }
                    }
                } finally {
                    val job=checkNotNull(coroutineContext[Job])
                    directOffers.remove(key,job)
                    if(!isActive) signalQueue.remove(peer to signal)
                }
            }
            if(directOffers.putIfAbsent(key,offer)==null) offer.start() else offer.cancel()
            return
        }
        check(enqueueSignal(peer,signal)) { "Очередь вызова заполнена" }
    }
    private fun enqueueSignal(peer:String,signal:CallSignal):Boolean = synchronized(signalQueue) {
        signalQueue.removeIf { !validCallSignal(it.second) }
        if(signalQueue.size>=256) return@synchronized false
        signalQueue.add(peer to signal)
        wake.trySend(Unit)
        if(signal.kind==CallSignalKind.OFFER || signal.kind==CallSignalKind.ANSWER) receiveWake.trySend(Unit)
        true
    }
    fun discardCall(peer: String,id: String) {
        directOffers.remove(peer to id)?.cancel()
        signalQueue.removeIf { it.first == peer && it.second.callId == id }
    }
    internal fun discardSignal(peer:String,id:String) {
        signalQueue.removeIf { it.first==peer && it.second.id==id }
    }
    @Synchronized fun start() {
        if(job?.isActive == true) return
        job = scope.launch {
            coroutineScope {
                launch {
                    combine(repo.ready,repo.state.map { it.diskUrl }.distinctUntilChanged()) { ready,url -> ready && url.isNotEmpty() }
                        .distinctUntilChanged().collect { connected -> if(connected) repo.prepareGroupDeliveries() }
                }
                launch {
                    while(isActive) {
                        refreshDiskQuota()
                        delay(15*60*1000L)
                    }
                }
                launch {
                    while(isActive) {
                        delay(5*60*1000L)
                        if(!repo.ready.value || historyRestore.value?.running==true || !account.isSignedIn() || api.rateLimitRemainingMillis()>0L) continue
                        try {
                            if(diskQuota.value.level !in setOf(DiskQuotaLevel.CRITICAL,DiskQuotaLevel.FULL)) {
                                archiveMutex.withLock {
                                    loadProgress()
                                    historyArchive.backup()
                                }
                            }
                            if(attachmentMaintenanceIdle()) {
                                if(repo.state.value.unusedCleanupPending) {
                                    repo.cleanUnusedAttachments(manual=true)
                                    if(repo.attachmentArchiveAvailable()) {
                                        val removed=cleanDeliveredDiskCopies(pressure=true)
                                        if(removed<4 && attachmentMaintenanceIdle() && repo.attachmentArchiveAvailable())
                                            repo.unusedCleanupPending(false)
                                    }
                                }
                                else if(repo.state.value.attachmentCleanupPending) repo.resumeAttachmentCleanup()
                                else if(repo.state.value.autoOffloadAttachments) repo.cleanAttachmentVault(manual=false)
                                else repo.collectUnusedAttachmentArchives()
                                if((repo.state.value.attachmentStoragePolicy.autoCleanUnused ||
                                    repo.state.value.emergencyAttachmentDeletes.isNotEmpty()) && !callHandshakeInProgress())
                                    cleanDeliveredDiskCopies()
                            }
                        } catch(e:CancellationException) { throw e }
                        catch(e:Exception) { app.submarine.Diagnostics.warning { "text history backup failed: ${e.javaClass.simpleName}" } }
                    }
                }
                launch {
                    while(isActive) {
                        refreshScheduledMacros()
                        delay(30_000)
                    }
                }
                launch {
                    repo.state.map { it.chatMacros.map { macro -> macro.enabled to macro.definition.source } }
                        .distinctUntilChanged().collect { refreshScheduledMacros() }
                }
                launch {
                    combine(repo.state.map { it.internetMessages },app.submarine.BackgroundConnection.directRestricted) { internetEnabled, restricted ->
                        internetEnabled && !restricted
                    }.distinctUntilChanged().collectLatest { enabled ->
                        if(!enabled) {
                            internetSignals.clear()
                            internetProbes.clear()
                            internet?.stop(preserveRecovery=true,preserveResume=repo.state.value.internetMessages)
                        } else coroutineScope {
                            launch {
                                app.submarine.BackgroundConnection.visibleState.collect { visible ->
                                    internet?.visibilityChanged(visible)
                                    if(visible) { wake.trySend(Unit); receiveWake.trySend(Unit) }
                                }
                            }
                            while(isActive) {
                                internet?.tick(progress?.uploaded.orEmpty(),allowGroupTraffic=!callHandshakeInProgress()) { peer ->
                                    direct.preferredMessageRoute(peer.id)==DirectRoute.WEBRTC || !direct.yggdrasil.canDispatch(peer)
                                }
                                delay(if(rtcInTransit.value.isNotEmpty()) 250L else 1_000L)
                            }
                        }
                    }
                }
                // Keep the focused handshake moving even while the normal sender is uploading
                // a message or retrying another mailbox. Calls retain priority.
                launch {
                    while(isActive) {
                        val state=repo.state.value
                        val peer=state.peers.firstOrNull { it.id==focusedInternetPeer && it.diskUrl.isNotEmpty() }
                        if(peer!=null && repo.ready.value && state.diskUrl.isNotEmpty() &&
                            app.submarine.BackgroundConnection.visible && !callHandshakeInProgress() &&
                            (api.rateLimitRemainingMillis()==0L || direct.yggdrasil.hasActiveRoute(peer.id)) && focusedControlsDue(peer)) {
                            try {
                                publishDirectControls(peer,advertiseYgg=true)
                            } catch(e:CancellationException) { throw e }
                            catch(e:Exception) { app.submarine.Diagnostics.warning { "direct messages: focused signaling failed (${e.javaClass.simpleName})" } }
                        }
                        delay(1_500L)
                    }
                }
                // A long inventory scan or an unfinished old attachment must not delay
                // the open chat's readiness proof. Reuse normal packet decoding and deduplication.
                launch {
                    while(isActive) {
                        val state=repo.state.value
                        val peer=state.peers.firstOrNull { it.id==focusedInternetPeer && it.diskUrl.isNotEmpty() }
                        val now=android.os.SystemClock.elapsedRealtime()
                        if(peer!=null && repo.ready.value && state.diskUrl.isNotEmpty() &&
                            app.submarine.BackgroundConnection.visible && !callHandshakeInProgress() &&
                            !app.submarine.BackgroundConnection.directRestrictedNow() && api.rateLimitRemainingMillis()==0L &&
                            (state.internetMessages && !direct.hasDirectWebRtc(peer.id) ||
                                state.yggdrasilEnabled && !direct.yggdrasil.hasActiveRoute(peer.id)) &&
                            now-(lastFocusedControlScan[peer.id] ?: 0L)>=3_000L) {
                            try {
                                val remote="/"+pair(peer.id,repo.identity.id)
                                val controls=buildMap {
                                    mailbox.listRecentMessages(peer.diskUrl,remote,System.currentTimeMillis()-180_000L) { name,revision ->
                                        if(isDirectDiskHandshakeFile(name) || name==YGG_CAPABILITY_FILE) put(name,revision)
                                    }
                                }
                                if(!callHandshakeInProgress() && focusedInternetPeer==peer.id)
                                    receivePeer(peer,inventory=controls,focusedControls=true)
                            } catch(e:CancellationException) { throw e }
                            catch(e:Exception) {
                                if(e !is DiskHttpException || e.status!=404)
                                    app.submarine.Diagnostics.warning { "direct messages: focused signaling poll failed (${e.javaClass.simpleName})" }
                            } finally { lastFocusedControlScan[peer.id]=android.os.SystemClock.elapsedRealtime() }
                        }
                        delay(3_000L)
                    }
                }
                val receiver = launch {
                    val calls=(context.applicationContext as? app.submarine.SubmarineApp)
                        ?.takeIf { !app.submarine.BuildConfig.GROUP_BOT && it.repository===repo }?.calls
                    val handshakePeer=calls?.state?.map { call ->
                        call?.takeIf { it.phase==CallPhase.OUTGOING || it.phase==CallPhase.INCOMING ||
                            it.phase==CallPhase.CONNECTING }?.peer
                    } ?: flowOf(null)
                    // A visibility change must not cancel a partially read packet. Calls still preempt polling.
                    handshakePeer.distinctUntilChanged().collectLatest { peer ->
                        var interval=ACTIVE_DISK_POLL_MS
                        while(isActive) {
                            val limit=diskIdlePollLimit(app.submarine.BackgroundConnection.visible || peer!=null,repo.state.value.backgroundPollSeconds)
                            val before=receipts.revision
                            if(peer==null) receiveOnce() else pollRecentCalls(peer)
                            if(receipts.revision != before || freshPacketUntil>android.os.SystemClock.elapsedRealtime()) interval=ACTIVE_DISK_POLL_MS
                            val rateLimit=api.rateLimitRemainingMillis()
                            val interrupted=if(rateLimit>0) {
                                delay(maxOf(interval,rateLimit))
                                false
                            } else withTimeoutOrNull(interval) { receiveWake.receive(); true } ?: false
                            interval=if(interrupted) ACTIVE_DISK_POLL_MS else minOf(limit,interval*2)
                        }
                    }
                }
                val sharedReceiver = launch {
                    while(isActive) {
                        receiveSharedOnce()
                        val interval=if(app.submarine.BackgroundConnection.visible) SHARED_FEED_POLL_MS
                            else diskIdlePollLimit(false,repo.state.value.backgroundPollSeconds)
                        val rateLimit=api.rateLimitRemainingMillis()
                        if(rateLimit>0) delay(maxOf(interval,rateLimit))
                        else withTimeoutOrNull(interval) { sharedReceiveWake.receive() }
                    }
                }
                val observer = launch {
                    repo.state.distinctUntilChanged { old,new ->
                        old.outbox==new.outbox && old.name==new.name && old.status==new.status && old.avatar==new.avatar &&
                            old.statusActivity[repo.identity.id]==new.statusActivity[repo.identity.id] &&
                            old.nickTints[repo.identity.id]==new.nickTints[repo.identity.id] &&
                            old.macroDefinitionsChangedAt==new.macroDefinitionsChangedAt &&
                            old.macroSourceValues==new.macroSourceValues && old.macroReceived==new.macroReceived
                    }.collect { wake.trySend(Unit) }
                }
                try { while(isActive) {
                    sendOnce()
                    val now=android.os.SystemClock.elapsedRealtime()
                    val pending=progress
                    val state=repo.state.value
                    val retryable=state.outbox.any { id ->
                        id !in pending?.uploaded.orEmpty() && (attachmentRetry[id] ?: 0L)<=now
                    } || pending?.pendingAcks?.keys?.any { (attachmentRetry[it] ?: 0L)<=now }==true
                    val interval=when {
                        signalQueue.isNotEmpty() || app.submarine.BackgroundConnection.visible -> 2_000L
                        retryable -> 5_000L
                        else -> diskIdlePollLimit(false,state.backgroundPollSeconds)
                    }
                    val rateLimit=api.rateLimitRemainingMillis()
                    if(rateLimit>0) delay(maxOf(interval,rateLimit))
                    else withTimeoutOrNull(interval) { wake.receive() }
                } } finally { observer.cancel(); receiver.cancel(); sharedReceiver.cancel() }
            }
        }
    }
    @Synchronized fun stop(preserveDirectResume:Boolean=false) {
        job?.cancel()
        job = null
        internet?.stop(preserveResume=preserveDirectResume)
        internetSignals.clear()
        internetProbes.clear()
        internetProofRequests.clear()
        profileJobs.values.forEach { it.cancel() }
        attachmentJobs.values.forEach { it.cancel() }
    }
    suspend fun stopAndJoin() {
        val active = job; stop(); active?.join()
        profileJobs.values.toList().forEach { it.cancelAndJoin() }
        attachmentJobs.values.toList().forEach { it.cancelAndJoin() }
    }
    // Keep cloud-progress readable by pre-retry clients. Write the attempt counter
    // first so a crash can skip a name but cannot reuse a stale done marker.
    private fun persistProgress(value:CloudProgress) {
        if(value.retryAttempts!=progress?.retryAttempts || files.exists("cloud-retries").not() && value.retryAttempts.isNotEmpty())
            files.write("cloud-retries",codec.encodeToString(value.retryAttempts).encodeToByteArray())
        files.write("cloud-progress",codec.encodeToString(value.copy(retryAttempts=emptyMap())).encodeToByteArray())
    }

    private fun loadProgress() = synchronized(progressLock) {
        if(progress == null) {
            val base=if(files.exists("cloud-progress")) codec.decodeFromString<CloudProgress>(files.read("cloud-progress").decodeToString()) else CloudProgress()
            val counters=if(files.exists("cloud-retries")) codec.decodeFromString<Map<String,Int>>(files.read("cloud-retries").decodeToString()) else emptyMap()
            if(base.retryAttempts.isNotEmpty()) persistProgress(base)
            progress=if(base.retryAttempts.isEmpty()) base.copy(retryAttempts=counters) else base
        }
        val saved=progress!!
        val path=repo.state.value.diskPath
        if(path.isNotEmpty()) {
            receipts.open(path,saved.received)
            if(saved.received.isNotEmpty()) {
                val migrated=saved.copy(received=emptySet())
                persistProgress(migrated)
                progress=migrated
            }
        }
        uploaded.value = progress!!.uploaded
    }
    private fun updateProgress(change: (CloudProgress) -> CloudProgress) = synchronized(progressLock) {
        loadProgress()
        val next = change(progress!!)
        if(next==progress) return@synchronized
        persistProgress(next); progress = next; uploaded.value = next.uploaded
    }
    internal suspend fun syncFromPush() {
        syncOnce()
        // The public folder listing can precede its last packet part. Retry within the existing wake job.
        if(freshPacketUntil>android.os.SystemClock.elapsedRealtime() && job?.isActive!=true) {
            delay(2_500)
            receiveOnce()
        }
        if(progress?.pendingAcks?.isNotEmpty()==true) {
            if(job?.isActive==true) wake.trySend(Unit) else sendOnce()
        }
    }

    suspend fun syncOnce() = coroutineScope {
        pushRelay?.scheduleMaintenance()
        launch { sendOnce() }
        launch { receiveOnce() }
        launch { receiveSharedOnce() }
        Unit
    }

    internal suspend fun pollRecentCalls(peerId:String?=null) = receiveMutex.withLock {
        withContext(Dispatchers.IO) {
            val own=repo.state.value
            if(!own.callsEnabled || own.diskUrl.isEmpty() || api.rateLimitRemainingMillis()>0L) return@withContext
            try { loadProgress() }
            catch(e:CancellationException) { throw e }
            catch(_:Exception) { return@withContext }
            exchangeDiskPeers(own.peers.filter { it.diskUrl.isNotEmpty() && (peerId==null || it.id==peerId) }) { peer ->
                if(api.rateLimitRemainingMillis()>0L) return@exchangeDiskPeers
                try { receivePeer(peer,onlyCalls=true) }
                catch(e:CancellationException) { throw e }
                catch(_:Exception) { /* The next scheduled pass can recover. */ }
            }
        }
    }

    internal suspend fun weatherBackup(file:String,force:Boolean=false,maxAgeSeconds:Int=900)=api.weatherBackup(file,force,maxAgeSeconds)

    internal suspend fun refreshMacro(key:String):Unit = macroMutex.withLock {
        val state=repo.state.value
        val macro=state.chatMacros.firstOrNull { it.key==key } ?: throw MacroFailure(MacroProblem.NO_SOURCE)
        val requested=state.macroSourcesFor(macro).groupBy { it.file }
        if(requested.isEmpty()) throw MacroFailure(MacroProblem.NO_SOURCE)
        val active=state.chatMacros.filter { it.enabled }.mapNotNull { it.definition.source }.groupBy { it.file }
        var problem:MacroFailure?=null
        for((file,sources) in requested) {
            val fields=(sources+active[file].orEmpty()).mapTo(linkedSetOf()) { it.field }
            try {
                val result=refreshMacroFile(file,fields)
                val missing=sources.firstOrNull { it.field in result.errors }
                if(problem==null && missing!=null)
                    problem=MacroFailure(result.errors.getValue(missing.field),"${file} · ${missing.field}")
            } catch(e:MacroFailure) {
                if(problem==null) problem=MacroFailure(e.problem,file,e.status)
            }
        }
        repo.publishMacroNumbers()
        if(problem!=null) throw problem
    }

    internal suspend fun prefetchImportedMacro(key:String):Unit = macroMutex.withLock {
        val state=repo.state.value
        val source=state.chatMacros.firstOrNull { it.key==key }?.definition?.source ?: return@withLock
        if(source.refreshSeconds==0 || state.macroSourceValues[source.cacheKey]?.value!=null || !account.isSignedIn())
            return@withLock
        val siblings=state.chatMacros.filter { it.enabled }.mapNotNull { it.definition.source }.filter { it.file==source.file }
        val fields=(siblings+source).mapTo(linkedSetOf()) { it.field }
        val result=refreshMacroFile(source.file,fields)
        result.errors[source.field]?.let { throw MacroFailure(it,"${source.file} · ${source.field}") }
    }

    private suspend fun refreshScheduledMacros() = macroMutex.withLock {
        try {
            val state=repo.state.value
            val files=state.chatMacros.filter { it.enabled }.mapNotNull { it.definition.source }.groupBy { it.file }
            macroSchedule.retain(files.keys)
            if(files.isEmpty()) return@withLock
            if(account.isSignedIn()) for((file,sources) in files) {
                if(!macroSchedule.due(file,sources,repo.state.value.macroSourceValues,System.currentTimeMillis(),
                        android.os.SystemClock.elapsedRealtime())) continue
                try { refreshMacroFile(file,sources.mapTo(linkedSetOf()) { it.field }) }
                catch(_:MacroFailure) { /* The failure status and last good values have been recorded. */ }
            }
            repo.publishMacroNumbers()
        } catch(e:CancellationException) { throw e }
        catch(e:Exception) { android.util.Log.d("SubmarineAqwa","Scheduled refresh failed: ${e.javaClass.simpleName}") }
    }

    private suspend fun refreshMacroFile(file:String,fields:Set<String>):MacroFields {
        val result=try { api.macroFields(file,fields) }
        catch(e:CancellationException) { throw e }
        catch(e:MacroFailure) {
            macroSchedule.record(file,fields,android.os.SystemClock.elapsedRealtime(),true)
            repo.updateMacroFile(file,fields,emptyMap(),System.currentTimeMillis())
            android.util.Log.d("SubmarineAqwa","$file stage=${e.stage ?: "parse"} problem=${e.problem} HTTP=${e.status ?: "-"}")
            throw e
        }
        macroSchedule.record(file,fields,android.os.SystemClock.elapsedRealtime(),result.errors.isNotEmpty())
        repo.updateMacroFile(file,fields,result.values,System.currentTimeMillis())
        return result
    }


    internal suspend fun checkAppDiskUsage():DiskAppUsage = api.appUsage().also { lastAppDiskUsage=it.bytes }

    suspend fun refreshDiskQuota(manualCleanup:Boolean=false) = quotaMutex.withLock {
        diskQuota.value=diskQuota.value.copy(loading=true,error=false)
        var cleaning=false
        try {
            if(!account.isSignedIn()) {
                diskQuota.value=DiskQuotaStatus()
                return@withLock
            }
            suspend fun readQuota():DiskQuota? = try { api.quota() } catch(e:DiskHttpException) {
                if(e.status!=403) throw e
                null
            }
            val before=readQuota()
            val full=diskQuota.value.knownFull && before==null
            diskQuota.value=diskQuota.value.copy(quota=before,knownFull=full,cleanupFailed=false,
                needsQuotaPermission=before==null,error=before==null)
            val policy=repo.state.value.attachmentStoragePolicy
            val appUsage=if(policy.diskLimitMiB>0) checkAppDiskUsage().bytes else 0L
            val critical=full || policy.diskPressure(appUsage,before?.free ?: Long.MAX_VALUE)
            if(manualCleanup || (critical && repo.state.value.cleanDiskCopiesAtQuota)) {
                cleaning=true
                val removed=cleanDeliveredDiskCopies(pressure=true)
                val after=if(removed>0 && before!=null) readQuota() else before
                diskQuota.value=DiskQuotaStatus(quota=after,cleanupChecked=true,removed=removed,loading=true,
                    needsQuotaPermission=after==null,error=after==null,knownFull=full && removed==0)
                if(removed>0) wake.trySend(Unit)
            }
        } catch(e: CancellationException) {
            throw e
        } catch(_: Exception) {
            diskQuota.value=diskQuota.value.copy(error=true,cleanupFailed=cleaning)
        } finally {
            diskQuota.value=diskQuota.value.copy(loading=false)
        }
    }

    private suspend fun cleanDeliveredDiskCopies(pressure:Boolean=false):Int = mutex.withLock {
        if(!attachmentMaintenanceIdle()) return@withLock 0
        val state=repo.state.value
        val owner=repo.identity.id
        val prefix="app:/submarine-"
        if(!state.diskPath.startsWith(prefix) || !validId(state.diskPath.removePrefix(prefix))) return@withLock 0
        loadProgress()
        val peers=state.peers.mapTo(hashSetOf()) { it.id }
        val edited=state.events.asSequence().filter { it.kind==Kind.EDIT && it.origin==owner }
            .mapTo(hashSetOf()) { it.chatId to it.messageId }
        val now=System.currentTimeMillis()
        val referenced=app.submarine.data.attachmentVaultPlan(state,owner).referencedHashes
        val candidates=state.events.asSequence().filter { it.chatId in peers && it.id !in progress!!.purgedAttachments }
            .filter { it.kind==Kind.MESSAGE && it.origin==owner && it.attachment!=null &&
                validId(it.id) && it.timestamp in 1..(now-7L*24*60*60*1000) &&
                it.id in state.delivered && it.id !in state.outbox && (it.chatId to it.messageId) !in edited }
            .filter { it.attachment?.sha256 !in referenced }
            .sortedBy { it.timestamp }.take(12).toList()
        var removed=0
        for(id in state.emergencyAttachmentDeletes.take(4)) {
            if(!attachmentMaintenanceIdle()) break
            val event=repo.state.value.events.eventById(id) ?: continue
            val latest=repo.state.value
            if(event.origin!=owner || event.kind!=Kind.MESSAGE || event.attachment==null ||
                id !in latest.hiddenMessages || id !in latest.delivered || id in latest.outbox ||
                !validId(id) || event.chatId !in peers ||
                event.attachment.sha256 in app.submarine.data.attachmentVaultPlan(latest,owner).referencedHashes) continue
            try { api.remove("${state.diskPath}/${pair(owner,event.chatId)}/$id.bin") }
            catch(e:DiskHttpException) { if(e.status!=404) throw e }
            repo.completeEmergencyAttachmentDelete(id)
            removed++
        }
        for(event in candidates) {
            if(removed>=4 || !attachmentMaintenanceIdle()) break
            val attachment=requireNotNull(event.attachment)
            if(!repo.unusedAttachmentEligible(attachment,pressure)) continue
            val path="${state.diskPath}/${pair(owner,event.chatId)}/${event.id}.bin"
            val exists=try {
                val file=api.api("GET","/resources",mapOf("path" to path,"fields" to "type,size"))
                file.optString("type")=="file" && file.optLong("size")>0
            } catch(e:DiskHttpException) {
                if(e.status!=404) throw e
                false
            }
            if(exists) { api.remove(path); removed++ }
            updateProgress { it.copy(purgedAttachments=(it.purgedAttachments+event.id).toList().takeLast(20_000).toSet()) }
        }
        if(removed<4) {
            val shared=state.events.asSequence().filter { it.origin==owner && it.attachment!=null && it.isGroupWire("meshLine") }
                .mapNotNull { event -> runCatching { codec.decodeFromString<GroupWire>(event.text).line?.id }.getOrNull()
                    ?.takeIf(::validId)?.let { it to event } }
                .groupBy({it.first},{it.second})
            for((id,copies) in shared) {
                if(removed>=4 || !attachmentMaintenanceIdle()) break
                if(copies.all { it.id in progress!!.purgedAttachments } || copies.any {
                    it.id !in state.delivered || it.id in state.outbox || it.timestamp !in 1..(now-7L*24*60*60*1000)
                }) continue
                val file=requireNotNull(copies.first().attachment)
                if(file.sha256 in referenced) continue
                if(!repo.unusedAttachmentEligible(file,pressure)) continue
                val root="${state.diskPath}/group-media"
                groupBlobLock(id).withLock {
                    api.remove("$root/$id.bin")
                    files.delete(groupBlobRecord(root,id,file.sha256))
                }
                val ids=copies.map { it.id }
                updateProgress { it.copy(purgedAttachments=(it.purgedAttachments+ids).toList().takeLast(20_000).toSet()) }
                removed++
            }
        }
        removed
    }
    private suspend fun sendOnce() = mutex.withLock { withContext(Dispatchers.IO) {
        if(!repo.ready.value || repo.state.value.diskUrl.isEmpty() || api.rateLimitRemainingMillis() > 0) return@withContext
        try {
            loadProgress()
            val outbox=repo.state.value.outbox.toHashSet()
            val now=ackClock()
            val progressBefore=progress!!
            if(progressBefore.uploaded.isNotEmpty() || progressBefore.retryAttempts.isNotEmpty() || progressBefore.sharedFeedPublished.isNotEmpty() ||
                progressBefore.fallbackPublished.isNotEmpty() || progressBefore.binarySmallPublished.isNotEmpty()) updateProgress { saved ->
                // A retry counter is written only after a successful publication.
                // Recover the status of retries already queued by older clients.
                val uploaded=(saved.uploaded+saved.retryAttempts.keys).intersect(outbox)
                val deadlines=saved.batchFallback.filterKeys(outbox::contains).toMutableMap()
                // Older progress stored no deadline for single-file uploads.
                for(id in uploaded) if((deadlines[id] ?: 0L)<=0L) deadlines[id]=nextDiskAckCheck(now,0)
                saved.copy(uploaded=uploaded,batchFallback=deadlines,retryAttempts=saved.retryAttempts.filterKeys(outbox::contains),
                    sharedFeedPublished=saved.sharedFeedPublished.mapValues { (_,events) -> events.intersect(outbox) }
                        .filterValues { it.isNotEmpty() },fallbackPublished=saved.fallbackPublished.intersect(outbox),
                    binarySmallPublished=saved.binarySmallPublished.intersect(outbox))
            }
            val callingPeers=signalQueue.mapTo(hashSetOf()) { it.first }
            val pendingReceiptPeers=progress!!.pendingAcks.keys.mapTo(hashSetOf()) { it.substringBefore(':') }
            val state=repo.state.value
            if(attachmentDirectFallback.isNotEmpty()) attachmentDirectFallback.keys.retainAll(state.outbox.toSet())
            if(attachmentFailedRoutes.isNotEmpty()) attachmentFailedRoutes.keys.retainAll(state.outbox.toSet())
            val focus=focusedInternetPeer
            val recent=System.currentTimeMillis()-90_000L
            val freshPeers=state.outbox.asSequence().filterNot(progress!!.uploaded::contains)
                .mapNotNull(state.events::eventById).filter {
                    (it.kind==Kind.MESSAGE || it.isDirectGroupTraffic()) && it.timestamp>=recent && !it.isGroupInvitationNotice()
                }.mapTo(hashSetOf()) { it.chatId }
            val focusedMembers=focusedGroupMembers(state)
            val pairingPeers=pushPairing?.exchangePeers.orEmpty()
            val peers=state.groupDiskPeers(repo.identity.id).sortedByDescending {
                when(it.id) {
                    in callingPeers -> 6
                    focus -> 5
                    in freshPeers -> 4
                    in pairingPeers -> 3
                    in pendingReceiptPeers -> 2
                    in focusedMembers -> 1
                    else -> if(internetSignals.containsKey(it.id) || internetProofRequests.containsKey(it.id) ||
                        internetProbes.containsKey(it.id)) 1 else 0
                }
            }
            val priority=peers.firstOrNull { it.id==focus && app.submarine.BackgroundConnection.visible && !callHandshakeInProgress() }
            exchangeDiskPeers(peers,priority,priorityInterval=2_000L,repeatPriority={
                focusedInternetPeer==focus && app.submarine.BackgroundConnection.visible && !callHandshakeInProgress() && api.rateLimitRemainingMillis()==0L
            }) { peer ->
                if(api.rateLimitRemainingMillis()>0 ||
                    (retryAfter[peer.id] ?: 0L)>android.os.SystemClock.elapsedRealtime()) return@exchangeDiskPeers
                try { syncPeer(peer); failures.remove(peer.id); retryAfter.remove(peer.id) }
                catch(e: CancellationException) { throw e }
                catch(e: Exception) {
                    app.submarine.Diagnostics.warning { "send failed type=${e.javaClass.simpleName} detail=${safeError(e)}" }
                    status.value = "${peer.displayName}: ${safeError(e)}"
                    val count = ((failures[peer.id] ?: 0)+1).coerceAtMost(4); failures[peer.id] = count
                    retryAfter[peer.id] = android.os.SystemClock.elapsedRealtime()+(1000L shl (count-1))+Random.nextLong(250L,750L)
                }
            }
        } catch(e: CancellationException) { throw e } catch(e: Exception) { status.value = safeError(e) }
    } }
    private suspend fun receiveOnce() = receiveMutex.withLock { withContext(Dispatchers.IO) {
        if(!repo.ready.value || repo.state.value.diskUrl.isEmpty() || api.rateLimitRemainingMillis() > 0) return@withContext
        try { loadProgress() } catch(e: Exception) { status.value = safeError(e); return@withContext }
        val focus=focusedInternetPeer
        val state=repo.state.value
        val groupMembers=focusedGroupMembers(state)
        val attachmentNotices=attachmentNoticePeers.toSet()
        attachmentNoticePeers.removeAll(attachmentNotices)
        val pairingPeers=pushPairing?.exchangePeers.orEmpty()
        val peers=state.groupDiskPeers(repo.identity.id).sortedByDescending {
            when(it.id) { in attachmentNotices -> 4; focus -> 3; in pairingPeers -> 2; in groupMembers -> 1; else -> 0 }
        }
        val priority=peers.firstOrNull { it.id==focus && app.submarine.BackgroundConnection.visible && !callHandshakeInProgress() }
        exchangeDiskPeers(peers,priority,repeatPriority={
            focusedInternetPeer==focus && app.submarine.BackgroundConnection.visible && !callHandshakeInProgress() && api.rateLimitRemainingMillis()==0L
        }) { peer ->
            if(api.rateLimitRemainingMillis()>0) return@exchangeDiskPeers
            try { receivePeer(peer) }
            catch(e: CancellationException) { throw e }
            catch(e: Exception) {
                app.submarine.Diagnostics.warning { "receive failed type=${e.javaClass.simpleName} detail=${safeError(e)}" }
                status.value = "${peer.displayName}: ${safeError(e)}"
            }
        }
    } }
    internal fun callHandshakeInProgress():Boolean {
        if(signalQueue.isNotEmpty()) return true
        val call=(context.applicationContext as? app.submarine.SubmarineApp)
            ?.takeIf { !app.submarine.BuildConfig.GROUP_BOT && it.repository===repo }?.calls?.state?.value
        return when(call?.phase) {
            CallPhase.OUTGOING, CallPhase.INCOMING, CallPhase.CONNECTING -> true
            else -> false
        }
    }

    private suspend fun receiveSharedOnce() = sharedReceiveMutex.withLock { withContext(Dispatchers.IO) {
        val state=repo.state.value
        if(!repo.ready.value || state.diskUrl.isEmpty() || callHandshakeInProgress() ||
            api.rateLimitRemainingMillis()>0L) return@withContext
        val self=repo.identity.id
        val groups=state.groups.filter { !it.closed && !it.invited && self in it.members &&
            it.sharedFeedPeers.any { peer -> it.canShareFeed(self,peer) } }
        if(groups.isEmpty()) return@withContext
        try { loadProgress() }
        catch(e:CancellationException) { throw e }
        catch(_:Exception) { return@withContext }
        // One background worker. Slow shared publications must not hold the ordinary receive lock.
        val focusedMembers=focusedGroupMembers(state)
        for(peer in state.groupDiskPeers(self).sortedByDescending { it.id in focusedMembers }) {
            if(callHandshakeInProgress() || api.rateLimitRemainingMillis()>0L) break
            if(groups.none { it.canShareFeed(self,peer.id) }) continue
            try { receiveSharedGroupText(peer) }
            catch(e:CancellationException) { throw e }
            catch(_:Exception) { /* The individual mailbox remains available as a fallback. */ }
        }
    } }

    private fun safeError(e: Exception) = when(e) {
        is java.net.SocketTimeoutException -> "Диск не ответил вовремя; очередь сохранена"
        is java.net.UnknownHostException -> "Нет доступа к Диску; очередь сохранена"
        is IllegalStateException -> e.message?.takeIf { it.startsWith("Диск:") || it.startsWith("Сначала") || it.startsWith("Срок входа") } ?: "Обмен приостановлен; очередь сохранена"
        else -> "Не удалось подтвердить или получить данные; очередь сохранена"
    }
    private fun peerRegularSmallFileReadiness(peer:String):Boolean? =
        regularSmallFilePeers[peer]?.takeIf { System.currentTimeMillis()-it.second in 0..900_000L }?.first

    private fun peerReadsRegularSmallFiles(peer:String):Boolean = peerRegularSmallFileReadiness(peer)==true

    private fun localReadsRegularSmallFiles():Boolean =
        app.submarine.BackgroundConnection.reachability.value.access==ServiceAccess.GOOGLE &&
            android.os.SystemClock.elapsedRealtime()>=binaryDownloadRetryAt

    private suspend fun upload(peer:Peer,name:String,payload:CloudPayload,onProgress:((Float)->Unit)?=null,
        attachmentBytes:ByteArray?=null,mayPublish:(()->Boolean)?=null,forceMetadata:Boolean=false,pairingNonce:String?=null):Boolean {
        if(mayPublish?.invoke()==false) return false
        val root = repo.state.value.diskPath+"/"+pair(repo.identity.id,peer.id)
        val compressed=java.io.ByteArrayOutputStream().also { output ->
            java.util.zip.DeflaterOutputStream(output).use { stream ->
                val packet=payload.packet
                if(attachmentBytes!=null) {
                    check(packet?.event?.attachment!=null && packet.data==null)
                    val marker="~submarine-attachment-${packet.event.id}~"
                    val json=codec.encodeToString(payload.copy(batchCap=true,regularSmallFiles=localReadsRegularSmallFiles(),packet=packet.copy(data=marker)))
                    val field="\"data\":\"$marker\""
                    val index=json.indexOf(field)
                    check(index>=0 && index==json.lastIndexOf(field))
                    val start=index+"\"data\":\"".length
                    stream.write(json.substring(0,start).encodeToByteArray())
                    val sink=object:java.io.FilterOutputStream(stream) {
                        override fun write(bytes:ByteArray,offset:Int,length:Int) = stream.write(bytes,offset,length)
                        override fun close() = Unit
                    }
                    java.util.Base64.getEncoder().wrap(sink).use { it.write(attachmentBytes) }
                    stream.write(json.substring(start+marker.length).encodeToByteArray())
                } else stream.write(codec.encodeToString(payload.copy(batchCap=true,regularSmallFiles=localReadsRegularSmallFiles())).encodeToByteArray())
            }
        }.toByteArray()
        if(name==LIVE_PROFILE || isDiskControlFile(name)) {
            val encrypted=repo.cloudCrypto.encrypt(peer,compressed)
            if(pairingNonce!=null && mailbox is DiskApi) {
                try { mailbox.upload("$root/$name",encrypted) }
                catch(e:CancellationException) { throw e }
                catch(e:Exception) {
                    if(e is DiskHttpException && e.status in setOf(401,429,507)) throw e
                }
                // Enrollment packets are infrequent. A nonce-specific immutable copy also
                // survives public listing caches that may hide an overwritten legacy file.
                mailbox.uploadSmall("$root/${pairingMetadataFile(name,pairingNonce).removeSuffix(".meta")}.bin",encrypted)
            } else mailbox.upload("$root/$name",encrypted)
            return true
        }
        val cacheKey = "upload-"+digest("${repo.state.value.diskPath}:${peer.id}:$name".toByteArray())
        val envelope = if(files.exists(cacheKey)) files.read(cacheKey) else repo.cloudCrypto.encrypt(peer,compressed).also {
            if(it.size <= 16_384) files.write(cacheKey,it)
        }
        val started = android.os.SystemClock.elapsedRealtime()
        try {
            val path="$root/$name"
            val normalInternet=app.submarine.BackgroundConnection.reachability.value.access==ServiceAccess.GOOGLE
            val preferSmallFile=mailbox is DiskApi && envelope.size<=16_384 && normalInternet &&
                !forceMetadata && peerReadsRegularSmallFiles(peer.id) && payload.packet?.call==null && started>=smallFileRetryAt
            val smallFilePublished=if(preferSmallFile && mailbox is DiskApi) {
                try {
                    if(!mailbox.uploadIf(path,envelope,onProgress,fastSmall=true,allowed=mayPublish ?: { true })) return false
                    true
                } catch(e:CancellationException) { throw e }
                catch(e:Exception) {
                    if(e is DiskHttpException && e.status in setOf(401,429,507)) throw e
                    smallFileRetryAt=android.os.SystemClock.elapsedRealtime()+60_000
                    false
                }
            } else false
            if(smallFilePublished) {
                onProgress?.invoke(ATTACHMENT_BYTES_SENT)
            } else if(mayPublish!=null && mailbox is DiskApi) {
                val published=if(envelope.size<=16_384) mailbox.uploadSmallIf(path,envelope,mayPublish)
                    else mailbox.uploadIf(path,envelope,onProgress,allowed=mayPublish)
                if(!published) return false
                if(envelope.size<=16_384) onProgress?.invoke(ATTACHMENT_BYTES_SENT)
            } else {
                if(mayPublish?.invoke()==false) return false
                if(envelope.size<=16_384) {
                    onProgress?.invoke(ATTACHMENT_BYTES_SENT)
                    mailbox.uploadSmall(path,envelope)
                } else if(onProgress!=null) mailbox.upload(path,envelope,onProgress)
                else mailbox.upload(path,envelope)
            }
            files.delete(cacheKey)
            val packets=payload.packets.ifEmpty { listOfNotNull(payload.packet) }
            val publishedIds=packets.mapNotNull { it.event?.id }.toSet().intersect(repo.state.value.outbox)
            if(publishedIds.isNotEmpty()) repo.publishedOnDisk(publishedIds)
            if(publishedIds.isNotEmpty()) updateProgress { saved ->
                if(smallFilePublished) saved.copy(binarySmallPublished=saved.binarySmallPublished+publishedIds)
                else saved.copy(fallbackPublished=saved.fallbackPublished+publishedIds,binarySmallPublished=saved.binarySmallPublished-publishedIds)
            }
            if(packets.any { it.call?.kind==CallSignalKind.OFFER }) pushRelay?.published(peer.id,call=true)
            else if(packets.any { it.event?.canBatchDiskText()==true }) pushRelay?.published(peer.id,call=false)
            app.submarine.Diagnostics.info { "upload ok bytes=${envelope.size} ms=${android.os.SystemClock.elapsedRealtime()-started}" }
            return true
        } catch(e: Exception) {
            if(e is DiskHttpException && e.status==507) {
                val wasFull=diskQuota.value.knownFull
                diskQuota.value=diskQuota.value.copy(knownFull=true)
                if(!wasFull) scope.launch { refreshDiskQuota() }
            }
            app.submarine.Diagnostics.warning { "upload failed bytes=${envelope.size} ms=${android.os.SystemClock.elapsedRealtime()-started} type=${e.javaClass.simpleName} detail=${safeError(e)}" }
            throw e
        }
    }

    private suspend fun decodeMailboxPayload(peer:Peer,bytes:ByteArray):CloudPayload {
        val compressed=repo.cloudCrypto.decrypt(peer,bytes)
        val plain=java.io.ByteArrayOutputStream()
        java.util.zip.InflaterInputStream(java.io.ByteArrayInputStream(compressed)).use { input ->
            val buffer=ByteArray(16384)
            while(true) {
                val count=input.read(buffer)
                if(count<0) break
                require(plain.size()+count<=MAX_FRAME)
                plain.write(buffer,0,count)
            }
        }
        return transportCodec.decodeFromString<CloudPayload>(plain.toString("UTF-8"))
    }

    internal suspend fun fetchPairingReply(probe:PairingReplyPoll) {
        if(!repo.ready.value || callHandshakeInProgress() || signalQueue.isNotEmpty() || api.rateLimitRemainingMillis()>0L) return
        val peer=repo.state.value.peers.firstOrNull { it.id==probe.peer && it.diskUrl.isNotEmpty() } ?: return
        val remote="/"+pair(peer.id,repo.identity.id)
        val pairing=pushPairing ?: return
        for(name in listOf(pairingMetadataFile(PAIR_REPLY_FILE,probe.nonce),PAIR_REPLY_FILE)) {
            if(pairing.replyPoll!=probe || callHandshakeInProgress() || signalQueue.isNotEmpty()) return
            try {
                val payload=decodeMailboxPayload(peer,mailbox.download(peer.diskUrl,"$remote/$name"))
                payload.packet?.data?.let { pairing.receive(peer,name,it) }
            } catch(e:CancellationException) { throw e }
            catch(e:Exception) {
                app.submarine.Diagnostics.info { "push pairing reply probe: ${if(e is DiskHttpException) e.status else e.javaClass.simpleName}" }
            }
        }
    }

    internal suspend fun fetchFocusedPairingRequest() {
        if(!repo.ready.value || !app.submarine.BackgroundConnection.visible || callHandshakeInProgress() || api.rateLimitRemainingMillis()>0L) return
        if(android.os.SystemClock.elapsedRealtime()-focusedInternetSince>120_000L) return
        val peer=repo.state.value.peers.firstOrNull { it.id==focusedInternetPeer && it.diskUrl.isNotEmpty() } ?: return
        val pairing=pushPairing ?: return
        val remote="/"+pair(peer.id,repo.identity.id)
        try {
            val payload=decodeMailboxPayload(peer,mailbox.download(peer.diskUrl,"$remote/$PAIR_REQUEST_FILE"))
            payload.packet?.data?.let { pairing.receive(peer,PAIR_REQUEST_FILE,it) }
        } catch(e:CancellationException) { throw e }
        catch(e:Exception) {
            if(e !is DiskHttpException || e.status!=404) app.submarine.Diagnostics.info { "push pairing request probe: ${if(e is DiskHttpException) e.status else e.javaClass.simpleName}" }
        }
    }
    private suspend fun listIncoming(peer:Peer):Map<String,String> {
        val path="/"+pair(peer.id,repo.identity.id)
        val now=android.os.SystemClock.elapsedRealtime()
        val wall=System.currentTimeMillis()
        val previous=incomingScans[peer.id]?.takeIf { it.url==peer.diskUrl }
        val full=previous!=null && (previous.fullAt==0L || now-previous.fullAt>=600_000L)
        val timestamps=if(full) mutableMapOf() else previous?.files.orEmpty().toMutableMap()
        val discovered=mutableMapOf<String,String>()
        if(full) mailbox.list(peer.diskUrl,path) { name,time -> discovered[name]=time }
        else mailbox.listRecentMessages(peer.diskUrl,path,((previous?.lastWall ?: (wall-600_000L)).coerceAtMost(wall)-120_000L).coerceAtLeast(0L)) { name,time ->
            discovered[name]=time
        }
        for((name,time) in discovered) {
            if(previous?.files?.get(name)?.let { it!=time }==true) {
                val marker=peer.id+":"+name
                packetFailures.remove(marker);packetRetryAfter.remove(marker)
            }
            timestamps[name]=time
        }
        incomingScans[peer.id]=IncomingScan(peer.diskUrl,wall,if(full) now else previous?.fullAt ?: 0L,timestamps)
        return timestamps
    }

    private val nextSharedFeedPoll=ConcurrentHashMap<String,Long>()
    private val sharedFeedPollInterval=ConcurrentHashMap<String,Long>()
    private data class SharedFeedScan(val capturedAt:Long,val files:Map<String,String>)
    private val sharedFeedBacklog=ConcurrentHashMap<String,SharedFeedScan>()
    private val sharedFeedRecentScans=ConcurrentHashMap<String,Long>()
    private val sharedFeedRootMutex=Mutex()
    private var sharedFeedRoot:String?=null

    private fun activeGroupRoute(peer:String):Boolean =
        repo.state.value.internetMessages && direct.hasDirectWebRtc(peer) || direct.yggdrasil.hasActiveRoute(peer)

    private suspend fun publishSharedGroupText(state:VaultState,event:Event):Boolean {
        if(!event.isGroupWire("meshLine") || event.attachment!=null || event.id in progress!!.retryAttempts ||
            callHandshakeInProgress()) return false
        val wire=codec.decodeFromString(GroupWire.serializer(),event.text)
        val lineId=wire.line?.id?.takeIf(::validId) ?: return false
        val self=repo.identity.id
        val group=state.groups.find { it.id==wire.group && !it.noAdminRelay && it.canShareFeed(self,event.chatId) } ?: return false
        if(mailbox is DiskApi && peerRegularSmallFileReadiness(event.chatId)==false) return false
        val root="${state.diskPath}/$SHARED_FEED_FOLDER"
        val record="shared-feed-"+digest("$root/$lineId".encodeToByteArray())
        return groupBlobLock(lineId).withLock {
            val currentProgress=progress!!
            if(event.id in currentProgress.uploaded) return@withLock true
            if(lineId in currentProgress.sharedFeedPublished || callHandshakeInProgress()) return@withLock false
            val saved=if(files.exists(record)) codec.decodeFromString(SharedFeedUpload.serializer(),files.read(record).decodeToString())
                else {
                    val routes=state.groupDiskPeers(self).associateBy { it.id }
                    val recipients=state.outbox.asSequence().mapNotNull { state.events.eventById(it) }.filter {
                        it.origin==self && it.id !in progress!!.uploaded &&
                            it.id !in progress!!.retryAttempts && it.attachment==null && it.text==event.text &&
                            group.canShareFeed(self,it.chatId) && (mailbox !is DiskApi || peerRegularSmallFileReadiness(it.chatId)!=false) &&
                            !waitForDirectGroupReceipt(it,System.currentTimeMillis(),activeGroupRoute(it.chatId))
                    }.mapNotNull { copy -> routes[copy.chatId]?.takeIf { it.hasGroupDiskKeys() }?.let { it to copy } }.toMap()
                    if(recipients.size<2 || recipients.values.none { it.id==event.id }) return@withLock false
                    val post=SharedGroupFeed.publish(repo.cloudCrypto,lineId,state.name,state.publishedStatus(),recipients)
                    SharedFeedUpload(recipients.values.mapTo(hashSetOf()) { it.id },post).also {
                        files.write(record,codec.encodeToString(SharedFeedUpload.serializer(),it).encodeToByteArray())
                    }
                }
            if(event.id !in saved.events) return@withLock false
            fun pendingCopies(latest:VaultState)=latest.outbox.asSequence().mapNotNull(latest.events::eventById)
                .filter { it.origin==self && it.text==event.text }.mapTo(hashSetOf()) { it.id }
            fun retirePreparedPost(latest:VaultState) {
                val pending=pendingCopies(latest)
                updateProgress { previous ->
                    previous.copy(sharedFeedPublished=previous.sharedFeedPublished+(lineId to pending))
                }
                files.delete(record)
            }
            val beforeOpeningFolder=repo.state.value
            if(!beforeOpeningFolder.canPublishSharedFeedPost(self,wire.group,saved.events)) {
                retirePreparedPost(beforeOpeningFolder)
                return@withLock false
            }
            val bytes=codec.encodeToString(SharedGroupPost.serializer(),saved.post).encodeToByteArray()
            if(bytes.size>SHARED_GROUP_MAX_BYTES) { files.delete(record); return@withLock false }
            sharedFeedRootMutex.withLock {
                if(sharedFeedRoot!=root) {
                    mailbox.mkdir(root)
                    sharedFeedRoot=root
                }
            }
            val latest=repo.state.value
            if(callHandshakeInProgress() || root!=latest.diskPath+"/$SHARED_FEED_FOLDER") return@withLock false
            if(!latest.canPublishSharedFeedPost(self,wire.group,saved.events)) {
                // Use individual delivery for the remaining members without replacing an earlier post.
                retirePreparedPost(latest)
                return@withLock false
            }
            val permitPublication={
                val current=repo.state.value
                !callHandshakeInProgress() && root==current.diskPath+"/$SHARED_FEED_FOLDER" &&
                    current.canPublishSharedFeedPost(self,wire.group,saved.events)
            }
            val path="$root/$lineId.bin"
            val uploadedPost=if(mailbox is DiskApi) mailbox.uploadIf(path,bytes,allowed=permitPublication)
                else if(permitPublication()) { mailbox.upload(path,bytes); true } else false
            if(!uploadedPost) {
                val current=repo.state.value
                if(root==current.diskPath+"/$SHARED_FEED_FOLDER" &&
                    !current.canPublishSharedFeedPost(self,wire.group,saved.events)) retirePreparedPost(current)
                return@withLock false
            }
            repo.publishedOnDisk(saved.events.toSet())
            val pendingLineEvents=pendingCopies(latest)
            updateProgress { previous ->
                // A late direct fallback must never replace a post that offline members still need.
                markUploaded(previous,saved.events).copy(sharedFeedPublished=previous.sharedFeedPublished+(lineId to pendingLineEvents))
            }
            files.delete(record)
            receiveWake.trySend(Unit)
            true
        }
    }

    private suspend fun receiveSharedGroupText(peer:Peer) {
        val self=repo.identity.id
        val state=repo.state.value
        if(state.groups.none { it.canShareFeed(self,peer.id) }) return
        val now=android.os.SystemClock.elapsedRealtime()
        if((nextSharedFeedPoll[peer.id] ?: 0L)>now) return
        val idleLimit=if(app.submarine.BackgroundConnection.visible && peer.id in focusedGroupMembers(state))
            SHARED_FEED_POLL_MS else SHARED_FEED_IDLE_POLL_MS
        val idleInterval=minOf(idleLimit,
            (sharedFeedPollInterval[peer.id] ?: (SHARED_FEED_POLL_MS/2))*2)
        sharedFeedPollInterval[peer.id]=idleInterval
        nextSharedFeedPoll[peer.id]=now+idleInterval
        val folder="/$SHARED_FEED_FOLDER"
        val capturedAt=System.currentTimeMillis()
        val scanKey=digest((state.diskPath+"\n"+peer.id+"\n"+peer.diskUrl).encodeToByteArray())
        val backlog=sharedFeedBacklog[scanKey]
        val timestamps=backlog?.files?.toMutableMap() ?: mutableMapOf()
        val lastPersisted=progress!!.sharedFeedScannedAt[scanKey]
        val cutoff=sharedFeedScanCutoff(backlog?.capturedAt ?: sharedFeedRecentScans[scanKey] ?: lastPersisted)
        try {
            mailbox.listRecentGroupPosts(peer.diskUrl,folder,cutoff) { name,time -> timestamps[name]=time }
        } catch(e:DiskHttpException) {
            if(e.status==404) return
            throw e
        }
        val names=timestamps.keys.filter { it.endsWith(".bin") && validId(it.removeSuffix(".bin")) }
        val recorded=receipts.recordedNames(peer.id,names.map { "$SHARED_FEED_FOLDER/$it" })
        val pending=names.filterNot { "$SHARED_FEED_FOLDER/$it" in recorded }
        if(pending.isNotEmpty()) {
            sharedFeedPollInterval[peer.id]=SHARED_FEED_POLL_MS
            nextSharedFeedPoll[peer.id]=now+SHARED_FEED_POLL_MS
        }
        val ready=pending.filter { (packetRetryAfter["${peer.id}:$SHARED_FEED_FOLDER/$it"] ?: 0L)<=now }
        val acks=mutableMapOf<String,String>()
        val completed=mutableListOf<String>()
        for(name in ready.sortedBy { timestamps[it] }.take(DISK_BATCH_EVENTS)) {
            val marker="${peer.id}:$SHARED_FEED_FOLDER/$name"
            try {
                val bytes=mailbox.download(peer.diskUrl,"$folder/$name",SHARED_GROUP_MAX_BYTES)
                require(bytes.size<=SHARED_GROUP_MAX_BYTES)
                val post=codec.decodeFromString(SharedGroupPost.serializer(),bytes.decodeToString())
                val packet=SharedGroupFeed.open(repo.cloudCrypto,peer,self,name.removeSuffix(".bin"),post)
                if(packet!=null) {
                    val event=requireNotNull(packet.event)
                    val wire=codec.decodeFromString(GroupWire.serializer(),event.text)
                    val group=repo.state.value.groups.find { it.id==wire.group }
                    if(group==null || group.invited) {
                        packetRetryAfter[marker]=now+10_000L
                        continue
                    }
                    if(!group.closed && self in group.members && peer.id in group.members) {
                        val historical=historyPacketTime(name,timestamps[name].orEmpty(),state.diskHistoryCutoff)
                        val result=repo.receive(peer.id,packet,historical)
                        val ack=result.acknowledgment
                        if(ack==null) {
                            packetRetryAfter[marker]=now+10_000L
                            continue
                        }
                        acks["$marker:$ack"]=ack
                    }
                }
                completed+=marker
                packetRetryAfter.remove(marker)
            } catch(e:CancellationException) { throw e }
            catch(_:Exception) { packetRetryAfter[marker]=now+30_000L }
        }
        if(acks.isNotEmpty()) {
            updateProgress { it.copy(pendingAcks=it.pendingAcks+acks) }
            wake.trySend(Unit)
        }
        completed.forEach { receipts.record(it) }
        if(completed.size==pending.size) {
            if(lastPersisted==null || capturedAt-lastPersisted>=5*60_000L) {
                updateProgress { saved ->
                    val checkpoints=(saved.sharedFeedScannedAt+(scanKey to capturedAt)).entries
                        .sortedByDescending { it.value }.take(2048).associate { it.key to it.value }
                    saved.copy(sharedFeedScannedAt=checkpoints)
                }
            }
            sharedFeedRecentScans[scanKey]=capturedAt
            sharedFeedBacklog.remove(scanKey)
        } else {
            val leftovers=pending.toHashSet().apply { removeAll(completed) }
            sharedFeedBacklog[scanKey]=SharedFeedScan(capturedAt,timestamps.filterKeys(leftovers::contains))
        }
    }

    private fun groupBlobLock(id: String):Mutex = groupBlobLocks[(id.hashCode() and Int.MAX_VALUE)%groupBlobLocks.size]

    private suspend fun groupBlobFor(event:Event,mayPublish:()->Boolean):GroupBlobKey? {
        val wire=codec.decodeFromString<GroupWire>(event.text)
        val line=requireNotNull(wire.line)
        require(validId(line.id))
        val file=requireNotNull(event.attachment)
        val root=repo.state.value.diskPath+"/group-media"
        return groupBlobLock(line.id).withLock {
            if(!mayPublish()) return@withLock null
            val record=groupBlobRecord(root,line.id,file.sha256)
            val saved=if(files.exists(record)) codec.decodeFromString<GroupBlobUpload>(files.read(record).decodeToString())
                else GroupBlobUpload(GroupBlobKey.create()).also { files.write(record,codec.encodeToString(it).encodeToByteArray()) }
            val path="$root/${line.id}.bin"
            val now=System.currentTimeMillis()
            val retry=event.id in progress?.uploaded.orEmpty() || progress?.retryAttempts?.containsKey(event.id)==true
            val checkRemote=saved.uploaded && retry && now-saved.checkedAt !in 0L..60_000L
            val intact=if(checkRemote && saved.ciphertextHash.isNotEmpty()) {
                try {
                    val remote=api.api("GET","/resources",mapOf("path" to path,"fields" to "sha256,size"))
                    remote.optLong("size")==file.size+16L && remote.optString("sha256")==saved.ciphertextHash
                } catch(e:DiskHttpException) {
                    if(e.status==404) false else throw e
                }
            } else false
            if(!saved.uploaded || checkRemote && !intact) {
                groupBlobRootMutex.withLock {
                    if(groupBlobRoot!=root) {
                        api.mkdir(root)
                        groupBlobRoot=root
                    }
                }
                val bytes=repo.attachmentBytes(repo.identity.id,file)
                val encrypted=saved.key.encrypt(wire.group,line.id,repo.identity.id,file,bytes)
                val uploaded=api.uploadIf(path,encrypted,onProgress={ fraction ->
                    transferProgress.update { progress -> progress+(event.id to fraction) }
                },allowed=mayPublish)
                if(!uploaded) return@withLock null
                files.write(record,codec.encodeToString(saved.copy(uploaded=true,ciphertextHash=digest(encrypted),checkedAt=now)).encodeToByteArray())
            } else if(checkRemote) {
                files.write(record,codec.encodeToString(saved.copy(checkedAt=now)).encodeToByteArray())
            }
            check(root==repo.state.value.diskPath+"/group-media")
            saved.key
        }
    }

    private fun groupBlobRecord(root:String,id:String,hash:String):String =
        "group-blob-"+digest("$root/$id/$hash".encodeToByteArray())

    private suspend fun readGroupBlob(peer:Peer,packet:Packet,key:GroupBlobKey?):Packet {
        if(key==null) return packet
        val event=requireNotNull(packet.event)
        require(event.isGroupWire("meshLine") && packet.data==null)
        val wire=codec.decodeFromString<GroupWire>(event.text)
        val line=requireNotNull(wire.line)
        val file=requireNotNull(event.attachment)
        require(validId(wire.group) && validId(line.id) && line.author==peer.id && line.attachment==file &&
            file.size in 1..MAX_ATTACHMENT)
        val state=repo.state.value
        if(state.events.any { it.id==event.id && it.origin==peer.id }) return packet
        val group=state.groups.find { it.id==wire.group } ?: error("Состав группы ещё не получен")
        require(!group.closed && !group.invited && peer.id in group.members && repo.identity.id in group.members)
        repo.expectIncomingAttachment(peer.id,line.id,wire.group,line.text,album=wire.albumPart(file)!=null)
        val encrypted=attachmentDownloads.withPermit {
            api.download(peer.diskUrl,"/group-media/${line.id}.bin",maxBytes=file.size+16)
        }
        val plain=key.decrypt(wire.group,line.id,peer.id,file,encrypted)
        return packet.copy(data=Base64.encodeToString(plain,Base64.NO_WRAP))
    }

    /**
     * History restore used to fetch one packet per HTTP round trip. Downloading a small
     * batch concurrently keeps the UI responsive and makes restoring a long conversation
     * noticeably faster while still decrypting and persisting packets in timestamp order.
     */
    private suspend fun prefetchHistory(peer:Peer,remote:String,names:List<String>):Map<String,ByteArray> = coroutineScope {
        val gate=Semaphore(4)
        names.map { name ->
            async(Dispatchers.IO) {
                gate.withPermit {
                    try { name to api.download(peer.diskUrl,"$remote/$name") }
                    catch(e: CancellationException) { throw e }
                    catch(_: Exception) { null }
                }
            }
        }.awaitAll().filterNotNull().toMap()
    }

    private suspend fun receivePeer(peer:Peer,inventory:Map<String,String>?=null,onlyCalls:Boolean=false,focusedControls:Boolean=false,stored:(Boolean)->Unit={}) {
        val remote = "/"+pair(peer.id,repo.identity.id)
        val state=repo.state.value
        val contact=state.peers.any { it.id==peer.id }
        val directPeer=contact || state.groupDirectPeer(repo.identity.id,peer.id)!=null
        val selected=state.diskHistoryContacts[peer.id]
        val cutoff=selected ?: state.diskHistoryCutoff
        val historyOnly=inventory!=null && !focusedControls
        val timestamps=try {
            inventory ?: if(onlyCalls) buildMap {
                mailbox.listRecentCalls(peer.diskUrl,remote,System.currentTimeMillis()-CALL_SIGNAL_TTL_MS) { name,modified ->
                    put(name,modified)
                }
            } else listIncoming(peer)
        } catch(e: IllegalStateException) {
            if(e is DiskHttpException && e.status == 404 && !historyOnly) {
                status.value = "${peer.displayName}: ожидаем встречное приглашение"
                return
            }
            throw e
        }
        val replyPoll=pushPairing?.replyPoll?.takeIf { it.peer==peer.id && !onlyCalls && !historyOnly && !callHandshakeInProgress() }
        val names=if(onlyCalls) timestamps.keys.filter { it.startsWith("call-") } else timestamps.keys.toList()

        val currentProfiles=currentCloudProfileFiles(names,timestamps)
        val modified=timestamps[LIVE_PROFILE].orEmpty()
        var recorded=receipts.recordedNames(peer.id,names)
        val repairNow=android.os.SystemClock.elapsedRealtime()
        if(!historyOnly && !onlyCalls && !focusedControls && contact && (receiptRepairNext[peer.id] ?: 0L)<=repairNow) {
            receiptRepairNext[peer.id]=repairNow+60_000
            val latest=repo.state.value
            val repair=recorded.asSequence().filter { it.endsWith(".bin") || it.endsWith(".meta") }
                .filter { recentDiskPublication(timestamps[it].orEmpty(),System.currentTimeMillis()-30L*24*60*60*1000) }
                .map { it.substringBeforeLast('.') }.filter(::validId).distinct()
                .filter { id -> id !in latest.hiddenMessages && latest.events.eventById(id)==null && "repair:${peer.id}:$id" !in receipts }
                .take(8).toList()
            var reopened=false
            for(id in repair) if(receipts.reopenMissingEvent(peer.id,id)) reopened=true
            if(reopened)
                recorded=receipts.recordedNames(peer.id,names)
        }
        val historic=names.mapNotNull { name ->
            if(name in recorded) null else
                historyPacketTime(name,timestamps[name].orEmpty(),cutoff)?.let { name to it }
        }.toMap()
        val historicalBatch=historic.entries.takeIf {
            historyOnly || selected!=null && peer.id !in state.diskHistoryPending
        }.orEmpty().sortedBy { it.value }.asSequence()
            .filter { (packetRetryAfter[peer.id+":"+it.key] ?: 0L)<=android.os.SystemClock.elapsedRealtime() }
            .take(if(historyOnly) 8 else 4).map { it.key }.toList()
        val recentCutoff=System.currentTimeMillis()-90_000L
        val eligibleNames = names.filter {
            val marker = peer.id+":"+it
            if(!contact && (it==MACRO_VALUES_FILE || it.startsWith("call-") || it.startsWith("00000000-"))) return@filter false
            if(isDiskControlFile(it)) {
                if(it==YGG_CAPABILITY_FILE && (!directPeer || historyOnly || !state.yggdrasilEnabled ||
                        app.submarine.BuildConfig.GROUP_BOT || direct.yggdrasil.localAddress()==null)) return@filter false
                if(isPairingFile(it)) {
                    if(!contact || historyOnly || app.submarine.BuildConfig.PUSH_PAIRING_OPERATOR.isEmpty()) return@filter false
                    if(pairingFileKind(it)==PAIR_REQUEST_FILE && repo.identity.id!=app.submarine.BuildConfig.PUSH_PAIRING_OPERATOR) return@filter false
                    if(pairingFileKind(it)==PAIR_REPLY_FILE &&
                        (replyPoll==null || it!=PAIR_REPLY_FILE && it!=pairingMetadataFile(PAIR_REPLY_FILE,replyPoll.nonce))) return@filter false
                }
                if((it==INTERNET_PROBE_FILE || it==INTERNET_PROOF_FILE) &&
                    (!directPeer || internet==null || !app.submarine.BackgroundConnection.visible)) return@filter false
                if(it==INTERNET_SIGNAL_FILE && (!directPeer || historyOnly || internet==null || !state.internetMessages || !app.submarine.BackgroundConnection.visible ||
                    app.submarine.BackgroundConnection.directRestrictedNow())) return@filter false
                val revision=timestamps[it].orEmpty()
                val last=macroRead[marker]
                return@filter (last==null || if(revision.isEmpty()) last.second<=android.os.SystemClock.elapsedRealtime() else last.first!=revision) &&
                    (packetRetryAfter[marker] ?: 0L)<=android.os.SystemClock.elapsedRealtime()
            }
            val counterpart=when {
                it.endsWith(".meta") -> it.removeSuffix(".meta")+".bin"
                it.endsWith(".bin") -> it.removeSuffix(".bin")+".meta"
                else -> ""
            }
            // Prefer a complete regular file when both representations exist. If it fails, metadata is still eligible.
            if(it.endsWith(".meta") && counterpart in timestamps && counterpart !in recorded && counterpart !in historic &&
                (packetRetryAfter[peer.id+":"+counterpart] ?: 0L)<=android.os.SystemClock.elapsedRealtime()) return@filter false
            it !in historic && (counterpart.isEmpty() || counterpart !in recorded) && (!it.startsWith("00000000-") || it in currentProfiles) &&
            (it!=LIVE_PROFILE || modified.isEmpty() || liveProfileModified[peer.id]!=modified) &&
            (it.startsWith("00000000-0000-0000-0000-000000000000.") || it !in recorded) &&
                (packetRetryAfter[marker] ?: 0L) <= android.os.SystemClock.elapsedRealtime()
        }
        val fastFocus=!historyOnly && !onlyCalls && peer.id==focusedInternetPeer && app.submarine.BackgroundConnection.visible
        val oldMetadataCutoff=System.currentTimeMillis()-600_000L
        fun oldMetadata(name:String)=name.endsWith(".meta") && !isDiskControlFile(name) && !name.startsWith("call-") &&
            !recentDiskPublication(timestamps[name].orEmpty(),oldMetadataCutoff)
        val orderedNames=eligibleNames.sortedWith(compareBy<String> { when {
            it.startsWith("call-0-") -> 0
            it.startsWith("call-") -> 1
            recentDiskPublication(timestamps[it].orEmpty(),recentCutoff) && !it.startsWith("ack-") && !isDiskControlFile(it) -> 2
            isDirectDiskHandshakeFile(it) || it==YGG_CAPABILITY_FILE -> 3
            it.startsWith("ack-") && recentDiskPublication(timestamps[it].orEmpty(),recentCutoff) -> 3
            isPairingFile(it) -> 4
            oldMetadata(it) -> 8
            it==MACRO_VALUES_FILE -> 6
            it.startsWith("00000000-") -> 7
            else -> 5
        } }.thenBy { timestamps[it].orEmpty().substringBefore('/') }.thenBy { it })
        val pendingNames=if(fastFocus) prioritizedDiskReceiveBatch(orderedNames.filterNot(::oldMetadata),6)+orderedNames.filter(::oldMetadata).take(1)
            else orderedNames.take(16)
        val batch=if(historyOnly) historicalBatch else pendingNames+if(fastFocus) historicalBatch.take(1) else historicalBatch
        val prefetched=if(historyOnly && batch.isNotEmpty()) prefetchHistory(peer,remote,batch) else emptyMap()
        for(name in batch) {
            val directControl=isDirectDiskHandshakeFile(name) || name==YGG_CAPABILITY_FILE
            val readLock=if(directControl) directReadLocks[Math.floorMod(peer.id.hashCode(),directReadLocks.size)] else null
            if(readLock!=null && !readLock.tryLock()) continue
            readingPackets.incrementAndGet()
            try {
                val marker = peer.id+":"+name
                if(directControl) {
                    val revision=timestamps[name].orEmpty()
                    val last=macroRead[marker]
                    if(last!=null && (if(revision.isEmpty()) last.second>android.os.SystemClock.elapsedRealtime() else
                        last.first==revision || runCatching {
                            OffsetDateTime.parse(last.first.substringBefore('/')).isAfter(OffsetDateTime.parse(revision.substringBefore('/')))
                        }.getOrDefault(false))) continue
                }
                val profile = name.startsWith("00000000-")
                if(!profile && !isDiskControlFile(name) && marker in receipts) continue
                if(name==LIVE_PROFILE && modified.isEmpty() && (profileReadAt[peer.id] ?: 0L) > android.os.SystemClock.elapsedRealtime()) continue
                val transferStarted=android.os.SystemClock.elapsedRealtime()
                // A Disk envelope may be text, metadata or a replay. It is not
                // evidence of an active direct attachment transfer.
                val bytes = prefetched[name] ?: if(historyOnly) error("Пакет истории не загружен") else try {
                    mailbox.download(peer.diskUrl,"$remote/$name")
                } catch(e:Exception) {
                    if(name.endsWith(".bin") && (e is java.net.UnknownHostException || e is java.net.SocketTimeoutException))
                        binaryDownloadRetryAt=android.os.SystemClock.elapsedRealtime()+300_000L
                    throw e
                }
                val payload=decodeMailboxPayload(peer,bytes)
                if(!historyOnly) payload.regularSmallFiles?.let { readable ->
                    val publishedAt=runCatching { OffsetDateTime.parse(timestamps[name].orEmpty().substringBefore('/')).toInstant().toEpochMilli() }.getOrNull()
                    if(publishedAt!=null && System.currentTimeMillis()-publishedAt in -60_000L..900_000L)
                        regularSmallFilePeers.compute(peer.id) { _,previous ->
                            if(previous==null || publishedAt>=previous.second) readable to publishedAt else previous
                        }
                }
                if(onlyCalls && payload.packet?.call==null) continue
                if(name==YGG_CAPABILITY_FILE) {
                    payload.packet?.data?.let {
                        direct.yggdrasil.observe(peer.id,it,payload.packet.status==YGG_ATTACHMENT_CAPABILITY)
                        app.submarine.Diagnostics.info { "direct messages: Yggdrasil address received" }
                    }
                    macroRead[marker]=timestamps[name].orEmpty() to (android.os.SystemClock.elapsedRealtime()+60_000)
                    packetFailures.remove(marker)
                    packetRetryAfter.remove(marker)
                    continue
                }
                if(isPairingFile(name)) {
                    val consumed=payload.packet?.data?.let { pushPairing?.receive(peer,name,it) }!=false
                    if(consumed) macroRead[marker]=timestamps[name].orEmpty() to (android.os.SystemClock.elapsedRealtime()+10_000)
                    else packetRetryAfter[marker]=android.os.SystemClock.elapsedRealtime()+10_000
                    continue
                }
                if(name==INTERNET_PROBE_FILE || name==INTERNET_PROOF_FILE) {
                    if(!historyOnly && directPeer) payload.directReadiness?.let { readiness ->
                        if(name==INTERNET_PROBE_FILE && readiness.available==null && readiness.validRemote()) {
                            internetProofRequests[peer.id]=readiness
                            app.submarine.Diagnostics.info { "direct messages: readiness probe received ageMs=${System.currentTimeMillis()-readiness.createdAt}" }
                            wake.trySend(Unit)
                        } else if(name==INTERNET_PROOF_FILE) {
                            app.submarine.Diagnostics.info { "direct messages: readiness proof received available=${readiness.available}" }
                            internet?.acceptProof(peer.id,readiness)
                        }
                    }
                    macroRead[marker]=timestamps[name].orEmpty() to (android.os.SystemClock.elapsedRealtime()+60_000)
                    packetFailures.remove(marker)
                    packetRetryAfter.remove(marker)
                    continue
                }
                if(name.startsWith(DISK_CAPABILITIES_PREFIX)) {
                    val feature=payload.packet?.data
                    if(feature?.startsWith(PUSH_CAPABILITY_DATA)==true) {
                        if(!historyOnly && contact) pushRelay?.observedCapability(peer.id,feature.removePrefix(PUSH_CAPABILITY_DATA),payload.batchHelloAt)
                        receipts.record(marker)
                        continue
                    }
                    val age=System.currentTimeMillis()-payload.batchHelloAt
                    if(payload.batchCap && payload.batchHelloAt>0L && age in -300_000L..DISK_BATCH_LEASE_MS) {
                        val now=android.os.SystemClock.elapsedRealtime()
                        batchCapUntil[peer.id]=now+DISK_BATCH_LEASE_MS
                        if((batchHelloSent[peer.id] ?: 0L)<=now) pendingBatchHello.add(peer.id)
                        wake.trySend(Unit)
                    }
                    receipts.record(marker)
                    continue
                }
                if(name==INTERNET_SIGNAL_FILE) {
                    if(internet?.accept(peer.id,requireNotNull(payload.internet))!=true) continue
                    macroRead[marker]=timestamps[name].orEmpty() to (android.os.SystemClock.elapsedRealtime()+60_000)
                    packetFailures.remove(marker)
                    packetRetryAfter.remove(marker)
                    continue
                }
                val packets=listOfNotNull(payload.packet)+payload.packets
                val acknowledgements=listOfNotNull(payload.ack)+payload.acks
                require(packets.isNotEmpty() || acknowledgements.isNotEmpty())
                require(packets.size<=DISK_BATCH_EVENTS && acknowledgements.size<=DISK_BATCH_ACKS &&
                    packets.all { it.version==1 } && acknowledgements.all(::validId))
                require(payload.packets.all { it.event!=null && it.event.attachment==null && it.call==null && it.data==null &&
                    it.macros==null } && (payload.packets.isEmpty() || payload.groupBlob==null))
                if(payload.batchCap && !historyOnly && name !in historic)
                    batchCapUntil[peer.id]=android.os.SystemClock.elapsedRealtime()+DISK_BATCH_LEASE_MS
                var restoredMessage=false
                val pendingReceipts=mutableMapOf<String,String>()
                if(acknowledgements.isNotEmpty()) {
                    val latest=repo.state.value
                    val personal=latest.peers.any { it.id==peer.id }
                    val ids=acknowledgements.toHashSet()
                    val accepted=latest.events.filter { it.id in ids && it.origin==repo.identity.id && it.chatId==peer.id &&
                        (personal || latest.allowsScopedGroupEvent(repo.identity.id,peer.id,it)) }
                    if(accepted.isNotEmpty()) {
                        repo.acknowledge(accepted,MessageRoute.DISK)
                        // Keep ciphertext until explicit cleanup; deleting subtrees can lock active writes.
                        val delivered=accepted.mapTo(hashSetOf()) { it.id }
                        updateProgress { it.copy(uploaded=it.uploaded-delivered,batchFallback=it.batchFallback-delivered,retryAttempts=it.retryAttempts-delivered) }
                    }
                }
                var deferredPacket:Exception?=null
                for(rawPacket in packets) {
                    try {
                    val latest=repo.state.value
                    val personal=latest.peers.any { it.id==peer.id }
                    if(!personal && !latest.allowsScopedGroupEvent(repo.identity.id,peer.id,rawPacket.event)) {
                        if(rawPacket.event!=null) deferredPacket=IllegalStateException("Packet admission deferred")
                        continue
                    }
                    val packet=readGroupBlob(peer,rawPacket,payload.groupBlob)
                    packet.event?.takeIf { it.kind==Kind.MESSAGE && it.attachment!=null && !historyOnly }?.let {
                        repo.expectIncomingAttachment(peer.id,it.id,text=it.text,album=it.albumId.isNotEmpty(),
                            immediate=android.os.SystemClock.elapsedRealtime()-transferStarted>=700)
                    }
                    val tint=if(personal && !profile && packet.event==null && packet.call==null) parseNickTint(packet.data) else null
                    val publishedAt=historic[name]
                    val before=repo.state.value
                    val event=packet.event.takeIf { publishedAt!=null }
                    val newHistoryMessage=event?.kind==Kind.MESSAGE && before.events.none { it.id==event?.id }
                    val groupLine=event?.takeIf { it.kind==Kind.GROUP }?.let {
                        val wire=codec.decodeFromString<GroupWire>(it.text)
                        val id=when(wire.op) {
                            "say" -> groupLineId(it.copy(origin=peer.id))
                            "line","meshLine" -> wire.line?.id
                            else -> null
                        }
                        id?.takeIf { id -> before.groups.find { group -> group.id==wire.group }?.lines.orEmpty().none { line -> line.id==id } }
                            ?.let { id -> wire.group to id }
                    }
                    val received = if(tint==null) repo.receive(peer.id,packet,publishedAt,presencePulse=name==LIVE_PROFILE && !historyOnly)
                        else { if(publishedAt==null) repo.receiveNickTint(peer.id,tint); null }
                    if(received==app.submarine.data.IncomingEventResult.RetryLater ||
                        received==app.submarine.data.IncomingEventResult.IdentityConflict) {
                        deferredPacket=IllegalStateException("Packet admission deferred")
                    }
                    val ack=received?.acknowledgment
                    if(ack!=null) restoredMessage=restoredMessage || newHistoryMessage || groupLine?.let { (group,id) ->
                        repo.state.value.groups.find { it.id==group }?.lines?.any { it.id==id }==true
                    }==true
                    if(personal && !app.submarine.BuildConfig.GROUP_BOT) packet.callWithInvitation()?.let { signal ->
                        if(recoverableMissedOffer(signal)) {
                            val app=context.applicationContext as? app.submarine.SubmarineApp
                            val active=app?.takeIf { it.repository===repo }?.calls?.state?.value
                            if(active?.id!=signal.callId || active.phase==CallPhase.ENDED) {
                                val log=CallLog(signal.callId,peer.id,true,signal.createdAt,0,MISSED_CALL)
                                if(repo.recordMissedCall(log) && app?.repository===repo) app.incomingCalls.postMissed(log)
                            }
                        } else if(validCallSignal(signal)) {
                            direct.acceptCloudSignal(peer.id,signal)
                            app.submarine.Diagnostics.info { "call received kind=${signal.kind} ageMs=${System.currentTimeMillis()-signal.createdAt}" }
                        }
                    }
                    if(ack!=null) pendingReceipts["$marker:$ack"]=ack
                    } catch(e:CancellationException) { throw e }
                    catch(e:Exception) { deferredPacket=e }
                }
                if(pendingReceipts.isNotEmpty()) {
                    updateProgress { it.copy(pendingAcks=it.pendingAcks+pendingReceipts) }
                    wake.trySend(Unit)
                }
                deferredPacket?.let { throw it }
                packetFailures.remove(marker)
                packetRetryAfter.remove(marker)
                if(name==LIVE_PROFILE) liveProfileModified[peer.id]=modified
                if(name==LIVE_PROFILE) profileReadAt[peer.id] = android.os.SystemClock.elapsedRealtime()+60_000
                if(name==MACRO_VALUES_FILE) macroRead[marker]=timestamps[name].orEmpty() to (android.os.SystemClock.elapsedRealtime()+60_000)
                else if(!name.startsWith("00000000-0000-0000-0000-000000000000.")) receipts.record(marker)
                if(name in historic) stored(restoredMessage)
            } catch(e: CancellationException) { throw e } catch(e: Exception) {
                app.submarine.Diagnostics.warning { "packet read failed type=${e.javaClass.simpleName} detail=${safeError(e)}" }
                val key=peer.id+":"+name
                val attempt=((packetFailures[key] ?: 0)+1).coerceAtMost(6)
                packetFailures[key]=attempt
                val incompleteDelay=when {
                    e !is IncompleteDiskPacket -> 0L
                    !recentDiskPublication(timestamps[name].orEmpty(),System.currentTimeMillis()-600_000L) ->
                        maxOf(600_000L,60_000L shl attempt).coerceAtMost(1_800_000L)
                    else -> 0L
                }
                if(e is IncompleteDiskPacket && incompleteDelay==0L && attempt<=2 && !historyOnly)
                    freshPacketUntil=android.os.SystemClock.elapsedRealtime()+5_000L
                if(contact && !historyOnly && !onlyCalls && e is IncompleteDiskPacket &&
                    attempt==1 && name.endsWith(".meta") && !name.startsWith("00000000-") &&
                    recentDiskPublication(timestamps[name].orEmpty(),recentCutoff)) {
                    repo.expectDiskMessage(peer.id,name.removeSuffix(".meta"))
                }
                val delayMs=if(e is IncompleteDiskPacket && incompleteDelay==0L) recentPacketRetryMs(attempt)
                    else maxOf(1000L shl attempt,incompleteDelay)
                packetRetryAfter[key]=android.os.SystemClock.elapsedRealtime()+delayMs+Random.nextLong(0L,250L)
                status.value="Один из пакетов ещё не подтверждён; остальные сообщения продолжают обрабатываться"
            } finally {
                readingPackets.decrementAndGet()
                readLock?.unlock()
            }
        }
        if(!historyOnly && !onlyCalls && peer.id==focusedInternetPeer)
            lastFocusedControlScan[peer.id]=android.os.SystemClock.elapsedRealtime()
    }
    private suspend fun ensurePeerMailbox(peer:Peer,own:VaultState):String {
        val root = own.diskPath+"/"+pair(repo.identity.id,peer.id)
        if(root !in knownRoots) { mailbox.mkdir(root); knownRoots.add(root) }
        return root
    }

    private suspend fun publishCallSignals(peer:Peer,own:VaultState) {
        signalQueue.removeIf { !validCallSignal(it.second) }
        for(entry in signalQueue.filter { it.first == peer.id }.take(4)) {
            val priority = when(entry.second.kind) { CallSignalKind.OFFER,CallSignalKind.ANSWER -> 0; CallSignalKind.ICE -> 1; else -> 2 }
            upload(peer,"call-$priority-${entry.second.id}.bin",CloudPayload(packet = Packet(name = own.name,status = own.publishedStatus(),call = entry.second,data=entry.second.sharedInvite?.wireData())))
            app.submarine.Diagnostics.info { "call sent kind=${entry.second.kind} ageMs=${System.currentTimeMillis()-entry.second.createdAt}" }
            signalQueue.remove(entry)
        }
    }

    internal suspend fun acceptYggRtcControl(peer:String,control:YggRtcControl):Boolean {
        val link=internet ?: return false
        if(!control.validRemote() || !repo.state.value.peers.any { it.id==peer }) return false
        val readiness=control.readiness
        if(readiness!=null) {
            if(readiness.available==null) {
                internetProofRequests.compute(peer) { _,previous ->
                    if(previous==null || readiness.createdAt>=previous.createdAt) readiness else previous
                }
                wake.trySend(Unit)
            } else link.acceptProof(peer,readiness)
            app.submarine.Diagnostics.info { "direct messages: readiness received via Yggdrasil available=${readiness.available}" }
            return true
        }
        return link.accept(peer,control.signal ?: return false)
    }

    private suspend fun publishRtcControl(peer:Peer,name:String,control:YggRtcControl):String {
        if(direct.yggdrasil.sendRtcControl(peer,control) { !callHandshakeInProgress() }) return "Yggdrasil"
        ensurePeerMailbox(peer,repo.state.value)
        upload(peer,name,CloudPayload(internet=control.signal,directReadiness=control.readiness))
        return "Disk"
    }

    private fun focusedControlsDue(peer:Peer):Boolean {
        val now=android.os.SystemClock.elapsedRealtime()
        return (internetRetryAt[peer.id] ?: 0L)<=now &&
            (internetSignals.containsKey(peer.id) || internetProofRequests.containsKey(peer.id) || internetProbes.containsKey(peer.id)) ||
            direct.yggdrasil.localAddress()?.let { address ->
                yggAdvertised[peer.id]?.let { it.first==address && it.second>now }!=true
            }==true
    }

    private suspend fun publishDirectControls(peer:Peer,advertiseYgg:Boolean) {
        val lock=directControlLocks[Math.floorMod(peer.id.hashCode(),directControlLocks.size)]
        if(!lock.tryLock()) return
        try {
            if(callHandshakeInProgress()) return
            internetSignals[peer.id]?.let { signal ->
                if(!repo.state.value.internetMessages || app.submarine.BackgroundConnection.directRestrictedNow() || !signal.valid())
                    internetSignals.remove(peer.id,signal)
                else if((internetRetryAt[peer.id] ?: 0L)<=android.os.SystemClock.elapsedRealtime()) try {
                    val route=publishRtcControl(peer,INTERNET_SIGNAL_FILE,YggRtcControl(signal=signal))
                    app.submarine.Diagnostics.info { "direct messages: sent ${if(signal.offer) "offer" else "answer"} via $route" }
                    internetSignals.remove(peer.id,signal)
                    internetRetryAt.remove(peer.id)
                } catch(e:CancellationException) { throw e }
                catch(e:Exception) {
                    app.submarine.Diagnostics.warning { "direct messages: signaling upload failed (${(e as? DiskHttpException)?.status ?: e.javaClass.simpleName})" }
                    internetRetryAt[peer.id]=android.os.SystemClock.elapsedRealtime()+15_000
                }
            }
            if(!callHandshakeInProgress()) publishDirectReadiness(peer)
            if(advertiseYgg && !callHandshakeInProgress()) publishYggAddress(peer,android.os.SystemClock.elapsedRealtime())
        } finally { lock.unlock() }
    }

    private suspend fun publishDirectReadiness(peer:Peer) {
        val now=android.os.SystemClock.elapsedRealtime()
        if((internetRetryAt[peer.id] ?: 0L)>now) return
        try {
            internetProofRequests[peer.id]?.let { probe ->
                val proof=internet?.answerProbe(peer.id,probe)
                if(proof!=null) {
                    val route=publishRtcControl(peer,INTERNET_PROOF_FILE,YggRtcControl(readiness=proof))
                    internetProofRequests.remove(peer.id,probe)
                    app.submarine.Diagnostics.info { "direct messages: readiness proof published via $route available=${proof.available}" }
                } else if(!probe.validRemote()) internetProofRequests.remove(peer.id,probe)
            }
            internetProbes[peer.id]?.let { probe ->
                if(probe.valid() && repo.state.value.internetMessages &&
                    app.submarine.BackgroundConnection.visible && !app.submarine.BackgroundConnection.directRestrictedNow()) {
                    val route=publishRtcControl(peer,INTERNET_PROBE_FILE,YggRtcControl(readiness=probe))
                    app.submarine.Diagnostics.info { "direct messages: readiness probe published via $route ageMs=${System.currentTimeMillis()-probe.createdAt}" }
                }
                internetProbes.remove(peer.id,probe)
            }
        } catch(e:CancellationException) { throw e }
        catch(e:Exception) {
            internetRetryAt[peer.id]=now+15_000
            app.submarine.Diagnostics.warning { "direct messages: readiness upload failed (${e.javaClass.simpleName})" }
        }
    }

    private suspend fun sendDirectText(peer:Peer,event:Event,webRtc:Boolean):Boolean {
        if(sendPreferredDirectMessage(direct.preferredMessageRoute(peer.id),
            webRtc={ webRtc && internet?.dispatch(peer.id,event)==true },
            yggdrasil={ direct.yggdrasil.sendPendingText(peer,event) })) return true
        // Allow the ordered direct workers one bounded window to free an ACK slot.
        val state=repo.state.value
        return event.id !in state.outbox || event.id in state.delivered ||
            (event.kind==Kind.MESSAGE && event.canUseInternetMessages() &&
                waitForDirectWindow(System.currentTimeMillis()-event.timestamp,
                    direct.yggdrasil.hasActiveRoute(peer.id) || webRtc && direct.hasDirectWebRtc(peer.id)))
    }

    private suspend fun publishYggAddress(peer:Peer,now:Long) {
        val address=direct.yggdrasil.localAddress() ?: return
        if(yggAdvertised[peer.id]?.let { it.first==address && it.second>now }==true) return
        try {
            if(api.rateLimitRemainingMillis()>0L) return
            ensurePeerMailbox(peer,repo.state.value)
            val advertisement="$address|${System.currentTimeMillis()}"
            upload(peer,YGG_CAPABILITY_FILE,CloudPayload(packet=Packet(name="",status=YGG_ATTACHMENT_CAPABILITY,data=advertisement)))
            yggAdvertised[peer.id]=address to (now+YGG_CAPABILITY_INTERVAL)
            app.submarine.Diagnostics.info { "direct messages: Yggdrasil address published" }
        } catch(e:CancellationException) { throw e }
        catch(_:Exception) { yggAdvertised[peer.id]=address to (now+30_000) }
    }

    private suspend fun preferredAttachmentRoute(peer:Peer,event:Event,priority:DirectMessagePriority):DirectAttachmentAttempt {
        if(event.id in repo.state.value.delivered) return DirectAttachmentAttempt.DELIVERED
        if(callHandshakeInProgress()) return DirectAttachmentAttempt.BUSY
        val rtcFirst=direct.preferredMessageRoute(peer.id,priority)==DirectRoute.WEBRTC
        val rtc:suspend ()->DirectAttachmentAttempt={ internet?.sendAttachment(peer,event) ?: DirectAttachmentAttempt.UNAVAILABLE }
        val ygg:suspend ()->DirectAttachmentAttempt={ direct.yggdrasil.sendAttachment(peer,event) }
        return if(rtcFirst) attemptDirectAttachment(rtc,ygg) else attemptDirectAttachment(ygg,rtc)
    }

    private suspend fun attachmentRoutes(peer:String)=
        (internet?.attachmentRouteToken(peer) to direct.yggdrasil.attachmentRouteToken(peer))

    private suspend fun directAttachmentReady(peer:String,id:String):Boolean {
        val routes=attachmentRoutes(peer)
        if(routes.first==null && routes.second==null) return false
        return (attachmentDirectFallback[id] ?: 0L)<=android.os.SystemClock.elapsedRealtime() ||
            attachmentFailedRoutes[id]!=routes
    }

    private fun startActiveAttachment(peer:Peer,event:Event) {
        val key=peer.id+":"+event.id
        val worker=scope.launch(start=CoroutineStart.LAZY) {
            try {
                while(event.id in repo.state.value.outbox) {
                    val routes=attachmentRoutes(peer.id)
                    val result=preferredAttachmentRoute(peer,event,repo.state.value.directMessagePriority)
                    if(result==DirectAttachmentAttempt.BUSY || result==DirectAttachmentAttempt.IN_PROGRESS) {
                        delay(350)
                        continue
                    }
                    if(!result.defersCloud) {
                        attachmentFailedRoutes[event.id]=routes
                        attachmentDirectFallback[event.id]=android.os.SystemClock.elapsedRealtime()+5_000L
                    }
                    break
                }
            } finally { transferProgress.update { it-event.id } }
        }
        if(attachmentJobs.putIfAbsent(key,worker)==null) {
            worker.invokeOnCompletion { attachmentJobs.remove(key,worker); wake.trySend(Unit) }
            worker.start()
        } else worker.cancel()
    }

    private suspend fun syncPeer(peer: Peer) {
        val own = repo.state.value
        val contact=own.peers.any { it.id==peer.id }
        val groupPeer=!contact && own.groupDirectPeer(repo.identity.id,peer.id)!=null
        val directPeer=contact || groupPeer
        val publishedStatus=if(contact) own.publishedStatus() else ""
        val saved=progress!!
        val pending=own.outbox.asSequence().mapNotNull { own.events.eventById(it) }
            .filter { it.chatId==peer.id && (contact || own.allowsScopedGroupEvent(repo.identity.id,peer.id,it)) }.toList()
        if(contact && !callHandshakeInProgress() && (direct.hasDirectWebRtc(peer.id) || direct.yggdrasil.hasActiveRoute(peer.id)) &&
            attachmentJobs.keys.none { it.startsWith(peer.id+":") }) {
            pending.firstOrNull { it.attachment!=null && it.kind in setOf(Kind.MESSAGE,Kind.EDIT) && it.id !in own.delivered }?.let {
                if(directAttachmentReady(peer.id,it.id)) startActiveAttachment(peer,it)
            }
        }
        val directControl=internetSignals.containsKey(peer.id) || internetProofRequests.containsKey(peer.id) || internetProbes.containsKey(peer.id)
        val focusedGroupPeer=groupPeer && peer.id in focusedGroupMembers(own)
        val publishGroupAddress=groupPeer && (focusedGroupPeer || pending.any { it.isDirectGroupTraffic() }) &&
            direct.yggdrasil.localAddress()!=null && (yggAdvertised[peer.id]?.second ?: 0L)<=android.os.SystemClock.elapsedRealtime()
        if(!contact && pending.isEmpty() && !directControl && !publishGroupAddress &&
            saved.pendingAcks.keys.none { it.startsWith(peer.id+":") }) return
        val root=ensurePeerMailbox(peer,own)
        if(contact) publishCallSignals(peer,own)
        val now=android.os.SystemClock.elapsedRealtime()
        val fresh=pending.filter { it.id !in saved.uploaded }
        // One fresh personal text can leave before readiness checks, group work or old receipts.
        val cutoff=System.currentTimeMillis()-90_000L
        val queuedControl=internetSignals.containsKey(peer.id) || internetProofRequests.containsKey(peer.id) ||
            internetProbes.containsKey(peer.id)
        val workBeforeText=queuedControl || pending.any { it.kind==Kind.GROUP } ||
            saved.pendingAcks.keys.any { it.startsWith(peer.id+":") }
        val priorityText=fresh.firstOrNull { event ->
            contact && workBeforeText && event.kind==Kind.MESSAGE && event.attachment==null && !event.isGroupInvitationNotice() &&
                event.timestamp>=cutoff && (attachmentRetry[event.id] ?: 0L)<=now
        }?.takeIf { event -> signalQueue.none { it.first==peer.id } && event.id in repo.state.value.outbox }
        if(directPeer) publishDirectControls(peer,advertiseYgg=contact && peer.id==focusedInternetPeer || publishGroupAddress)
        if(priorityText!=null && !sendDirectText(peer,priorityText,own.internetMessages)) {
            uploadTextBatch(peer,listOf(Packet(name=own.name,status=publishedStatus,event=priorityText)))
        }
        val batchSupported=(batchCapUntil[peer.id] ?: 0L)>now
        // A recipient may be unable to download a regular file even though its upload succeeded.
        val recipientReadiness=peerRegularSmallFileReadiness(peer.id)
        val sharedIds=saved.sharedFeedPublished.values.flatten().toSet()
        val metadataRetry=if(mailbox is DiskApi && recipientReadiness!=true) pending.firstOrNull { event ->
            event.id in saved.uploaded && event.id !in saved.fallbackPublished && event.attachment==null &&
                (event.id !in sharedIds || recipientReadiness==false) &&
                (event.kind!=Kind.GROUP || event.canBatchDiskText()) && (attachmentRetry[event.id] ?: 0L)<=now
        } else null
        val binaryRetry=pending.firstOrNull { event ->
            event.id in saved.binarySmallPublished && (saved.batchFallback[event.id] ?: Long.MAX_VALUE)<=ackClock() &&
                (attachmentRetry[event.id] ?: 0L)<=now
        }
        val retry=metadataRetry ?: binaryRetry ?: nextUnconfirmed(pending,saved.uploaded,saved.batchFallback,ackClock(),nextAckRetry[peer.id] ?: 0L)
        val remaining=fresh.filterNot { it.id==priorityText?.id }
        val eligible=if(retry==null) remaining else remaining+retry
        val wallTime=System.currentTimeMillis()
        val deferGroupText=callHandshakeInProgress()
        val pendingTexts=eligible.filter { it.attachment==null && (attachmentRetry[it.id] ?: 0L)<=now &&
            (!it.isDirectGroupTraffic() || !deferGroupText && !waitForDirectGroupReceipt(it,wallTime,activeGroupRoute(peer.id))) }
        val shared=hashSetOf<String>()
        for(event in pendingTexts.asSequence().filter { it!=retry && it.isGroupWire("meshLine") }.take(4)) {
            try { if(publishSharedGroupText(own,event)) shared+=event.id }
            catch(e:CancellationException) { throw e }
            catch(e:Exception) {
                app.submarine.Diagnostics.warning { "shared group post failed (${e.javaClass.simpleName}); using individual mailbox" }
            }
        }
        val texts=pendingTexts.filterNot { it.id in shared || it!=retry && it.id in progress!!.uploaded }
        val urgent=urgentDiskText(texts,System.currentTimeMillis())
        if(urgent!=null && signalQueue.none { it.first==peer.id } && urgent.id in repo.state.value.outbox &&
            !(contact && !urgent.isDirectGroupTraffic() && sendDirectText(peer,urgent,own.internetMessages))) {
            uploadTextBatch(peer,listOf(Packet(name=own.name,status=publishedStatus,event=urgent)))
        }
        if(contact && signalQueue.none { it.first==peer.id }) {
            val pairing=pushPairing
            pairing?.outbound(peer.id)?.let { delivery ->
                try {
                    upload(peer,delivery.file,CloudPayload(packet=Packet(name=own.name,status="",data=delivery.data)),pairingNonce=delivery.nonce)
                    pairing.sent(peer.id,delivery)
                } catch(e:CancellationException) { throw e }
                catch(e:Exception) {
                    app.submarine.Diagnostics.warning { "push pairing upload delayed (${e.javaClass.simpleName})" }
                }
            }
        }
        if((peer.id in pendingBatchHello || !batchSupported && texts.size>=3) &&
            (batchHelloSent[peer.id] ?: 0L)<=now && (batchHelloAttempt[peer.id] ?: 0L)<=now) {
            val interval=DISK_BATCH_LEASE_MS/3
            val timestamp=System.currentTimeMillis().let { it-it%interval }
            val identifier=diskBatchId("hello",listOf(timestamp.toString()))
            try {
                upload(peer,"$DISK_CAPABILITIES_PREFIX$identifier.bin",CloudPayload(batchHelloAt=timestamp))
                batchHelloSent[peer.id]=now+interval
                pendingBatchHello.remove(peer.id)
            } catch(e:CancellationException) { throw e }
            catch(_:Exception) { batchHelloAttempt[peer.id]=now+30_000L }
        }
        val pendingGroups=progress!!.pendingAcks.entries.asSequence()
            .filter { it.key.startsWith(peer.id+":") && (attachmentRetry[it.key] ?: 0L)<=now }
            .groupBy { it.value }.values.toList()
        val ackLimit=if(batchSupported) DISK_BATCH_ACKS else 4
        val pendingAcks=if(pendingGroups.size<=ackLimit) pendingGroups else {
            val events=repo.state.value.events
            val oldest=pendingGroups.first()
            val recent=pendingGroups.drop(1).sortedByDescending { events.eventById(it.first().value)?.timestamp ?: 0L }
            listOf(oldest)+recent.take(ackLimit-1)
        }
        for(receipts in if(batchSupported) listOf(pendingAcks.flatten()).filter { it.isNotEmpty() } else pendingAcks) {
            if(signalQueue.any { it.first == peer.id }) { wake.trySend(Unit); break }
            val markers=receipts.map { it.key }.toSet()
            val ids=receipts.map { it.value }.distinct().sorted()
            // Bind the receipt object to the packet attempt. Older peers still read the same ACK payload.
            val eventId=ids.singleOrNull()
            val initialSingle=eventId!=null && listOf("bin","meta").any { markers.singleOrNull()=="${peer.id}:$eventId.$it:$eventId" }
            val ackId=if(initialSingle) ids.single() else diskBatchId("acks",markers.sorted())
            val name="ack-$ackId.bin"
            val payload=if(ids.size==1) CloudPayload(ack=ids.single()) else CloudPayload(acks=ids)
            try {
                val directReceipt=!callHandshakeInProgress() && (internet?.sendDiskReceipts(peer.id,ids)==true ||
                    direct.yggdrasil.sendDiskReceipts(peer,ids))
                if(!directReceipt) upload(peer,name,payload)
            }
            catch(e:CancellationException){throw e}
            catch(e:Exception){
                val nextAttempt=android.os.SystemClock.elapsedRealtime()+10_000
                markers.forEach { attachmentRetry[it]=nextAttempt }
                continue
            }
            markers.forEach(attachmentRetry::remove)
            updateProgress { it.copy(pendingAcks=it.pendingAcks-markers) }
        }
        val control=texts.firstOrNull { it.isGroupWire("revokeInvite") || it.isGroupWire("invite") }
            ?: texts.firstOrNull { it.isGroupRoutingControl() }
        val candidates=listOfNotNull(control)+texts.filter { it!=control && it!=urgent }
        val sendToDisk=mutableListOf<Packet>()
        var textBytes=0
        for(event in candidates.take(if(batchSupported) DISK_BATCH_EVENTS else 2)) {
            if(signalQueue.any { it.first == peer.id }) { wake.trySend(Unit); break }
            if(event.id !in repo.state.value.outbox || (contact && !event.isDirectGroupTraffic() && sendDirectText(peer,event,own.internetMessages))) continue
            val packet=Packet(name=own.name,status=publishedStatus,event=event)
            val size=if(batchSupported) codec.encodeToString(packet).encodeToByteArray().size else 0
            if(batchSupported && event.id !in progress!!.batchFallback && event.canBatchDiskText() && textBytes+size<=DISK_BATCH_TEXT_BYTES) {
                textBytes+=size
                sendToDisk+=packet
                continue
            }
            try {
                uploadEvent(peer,event.id,CloudPayload(packet=packet))
            } catch(e: CancellationException) { throw e } catch(e: Exception) { sendErrors[event.id]=safeError(e); attachmentRetry[event.id] = android.os.SystemClock.elapsedRealtime()+5_000; knownRoots.remove(root); status.value = "Вложение или пакет ждёт доступа к файловым серверам Диска" }
            if(batchSupported && event!=control) break
        }
        if(sendToDisk.isNotEmpty() && signalQueue.none { it.first==peer.id }) {
            val packets=sendToDisk.filter { requireNotNull(it.event).id in repo.state.value.outbox }
            if(packets.isNotEmpty()) uploadTextBatch(peer,packets)
        }
        // Receive messages/call offers before attempting a potentially blocked large upload.
        if(signalQueue.none { it.first==peer.id } && attachmentJobs.keys.none { it.startsWith(peer.id+":") }) eligible.firstOrNull {
            it.attachment != null && attachmentJobs[peer.id+":"+it.id]?.isActive != true &&
                (attachmentRetry[it.id] ?: 0L) <= android.os.SystemClock.elapsedRealtime() &&
                groupMailboxPublication(peer.id,listOf(it))?.invoke()!=false
        }?.let { event ->
            val key=peer.id+":"+event.id
            val worker=scope.launch(start=CoroutineStart.LAZY) {
                try {
                    attachmentUploads.withPermit {
                        val allowed=groupMailboxPublication(peer.id,listOf(event))
                        if(event.id !in repo.state.value.outbox || allowed?.invoke()==false) return@withPermit
                        suspend fun tryDirectBeforeCloud():Boolean {
                            if(!contact || event.kind !in setOf(Kind.MESSAGE,Kind.EDIT)) return false
                            if(event.id !in repo.state.value.outbox) return true
                            if(callHandshakeInProgress()) return true
                            if(event.id in progress!!.uploaded || !directAttachmentReady(peer.id,event.id)) return false
                            val routes=attachmentRoutes(peer.id)
                            val result=preferredAttachmentRoute(peer,event,repo.state.value.directMessagePriority)
                            if(result.defersCloud) {
                                delay(350)
                                return true
                            }
                            attachmentFailedRoutes[event.id]=routes
                            attachmentDirectFallback[event.id]=android.os.SystemClock.elapsedRealtime()+5_000L
                            return false
                        }
                        if(tryDirectBeforeCloud()) return@withPermit
                        val blob=if(event.isGroupWire("meshLine")) {
                            groupBlobFor(event,requireNotNull(allowed)) ?: return@withPermit
                        } else null
                        val bytes=if(blob==null) repo.attachmentBytes(repo.identity.id,requireNotNull(event.attachment)) else null
                        if(event.id !in repo.state.value.outbox || tryDirectBeforeCloud()) return@withPermit
                        val payload=CloudPayload(packet=Packet(name=own.name,status=publishedStatus,event=event),groupBlob=blob)
                        if(!uploadEvent(peer,event.id,payload,bytes)) return@withPermit
                        sendErrors.remove(event.id)
                        attachmentRetry.remove(event.id)
                        if(event.isGroupWire("meshLine") || event.isGroupWire("line") || event.isGroupWire("say")) {
                            scope.launch { announceGroupAttachment(peer,event) }
                        }
                    }
                } catch(e: CancellationException) { throw e }
                catch(e: Exception) { sendErrors[event.id]=safeError(e); attachmentRetry[event.id] = android.os.SystemClock.elapsedRealtime()+60_000 }
                finally { transferProgress.update { it-event.id } }
            }
            if(attachmentJobs.putIfAbsent(key,worker)==null) {
                worker.invokeOnCompletion { attachmentJobs.remove(key,worker); wake.trySend(Unit) }
                worker.start()
            } else worker.cancel()
        }
        if(!contact) return
        if(!callHandshakeInProgress()) publishDirectControls(peer,advertiseYgg=true)
        val statusTime=own.statusActivity[repo.identity.id]?.toString()
        val pulse=repo.onlineAt
        val needsPulse=own.keepOnline && pulse>(sentOnline[peer.id] ?: 0L) && System.currentTimeMillis()-pulse in 0L..180_000L
        val persistentStatus=own.renderLegacyStatus(own.status).renderMacros(emptyMap()).text.take(80)
        val relayCapability=pushRelay?.advertisedCapability()
        val profileKey = digest("${own.name}\n${persistentStatus}\n${own.avatar}${statusTime?.let { "\n$it" }.orEmpty()}${relayCapability?.let { "\npush=$it" }.orEmpty()}".toByteArray())
        val macroPublication=own.macroPublication(peer.id,repo.identity.id)
        val needsMacros=macroPublication!=null && macroUploaded[peer.id]!=macroPublication
        val tint=own.nickTints[repo.identity.id]
        val needsTint=tint!=null && tintUploaded[peer.id]!=tint.revision
        if((profileUploaded[peer.id] != profileKey || needsTint || needsPulse || needsMacros) && profileJobs[peer.id]?.isActive != true && (profileRetryAt[peer.id] ?: 0L) <= android.os.SystemClock.elapsedRealtime()) {
            profileJobs[peer.id] = scope.launch {
                profileLocks.getOrPut(peer.id) { Mutex() }.withLock {
                    try {
                        if(profileUploaded[peer.id]!=profileKey) {
                            val name="00000000-${profileKey.take(4)}-${profileKey.substring(4,8)}-${profileKey.substring(8,12)}-${profileKey.substring(12,24)}.bin"
                            upload(peer,name,CloudPayload(packet = Packet(name = own.name,status = publishedStatus,avatar = own.avatar,data=statusTime)))
                            if(relayCapability!=null) {
                                val id=diskBatchId("push-v2",listOf(profileKey))
                                upload(peer,"$DISK_CAPABILITIES_PREFIX$id.bin",CloudPayload(batchHelloAt=System.currentTimeMillis(),
                                    packet=Packet(name=own.name,status=publishedStatus,data=PUSH_CAPABILITY_DATA+relayCapability)))
                            }
                            profileUploaded[peer.id]=profileKey
                        }
                        if(needsTint && tint!=null) {
                            val data=tint.profileData(null)
                            val id=java.util.UUID.nameUUIDFromBytes("nick/${repo.identity.id}/$data".toByteArray())
                            upload(peer,"$id.bin",CloudPayload(packet=Packet(name=own.name,status=publishedStatus,data=data)))
                            tintUploaded[peer.id]=tint.revision
                        }
                        if(needsPulse && repo.state.value.keepOnline) {
                            upload(peer,LIVE_PROFILE,CloudPayload(packet=Packet(name=own.name,status=publishedStatus,avatar=own.avatar,data=maxOf(pulse,statusTime?.toLongOrNull() ?: 0L).toString())))
                            sentOnline[peer.id]=pulse
                        }
                        if(needsMacros && macroPublication!=null) {
                            upload(peer,MACRO_VALUES_FILE,CloudPayload(packet=Packet(name=own.name,status=publishedStatus,
                                data=MACRO_PUBLICATION_PACKET,macros=macroPublication)))
                            macroUploaded[peer.id]=macroPublication
                        }
                        profileRetryAt.remove(peer.id)
                    } catch(e: CancellationException) { throw e }
                    catch(_: Exception) { profileRetryAt[peer.id] = android.os.SystemClock.elapsedRealtime()+30_000 }
                }
            }
        }
        status.value = "Диск доступен · ${peer.displayName} · очередь: ${repo.state.value.outbox.size}"
    }

    private suspend fun announceGroupAttachment(peer:Peer,event:Event) {
        if(callHandshakeInProgress() || !activeGroupRoute(peer.id)) return
        val group=codec.decodeFromString(GroupWire.serializer(),event.text).group
        if(!repo.state.value.canNotifyGroupDisk(repo.identity.id,peer.id,group)) return
        if(internet?.announceGroupDiskReady(peer.id,group)!=true) {
            direct.yggdrasil.announceGroupDiskReady(peer,group,event.id) { !callHandshakeInProgress() }
        }
    }

    private fun groupMailboxPublication(peer:String,events:List<Event>):(()->Boolean)? {
        val scopes=events.mapNotNull { event -> event.groupMailboxContentScope()?.let { event.id to it } }
        if(scopes.isEmpty()) return null
        val path=repo.state.value.diskPath
        val self=repo.identity.id
        return {
            val state=repo.state.value
            val callInProgress=callHandshakeInProgress()
            state.diskPath==path && scopes.all { (id,group) ->
                state.canPublishGroupMailboxContent(self,peer,id,group,callInProgress)
            }
        }
    }

    private suspend fun uploadEvent(peer:Peer,id:String,payload:CloudPayload,attachmentBytes:ByteArray?=null):Boolean {
        val allowed=groupMailboxPublication(peer.id,listOfNotNull(payload.packet?.event))
        if(allowed?.invoke()==false) return false
        sendingToDisk.update { it+id }
        try {
            val report:((Float)->Unit)?=if(payload.packet?.event?.attachment!=null) ({ fraction ->
                transferProgress.update { progress -> progress+(id to maxOf(fraction,progress[id] ?: 0f)) }
            }) else null
            val (name,attempt)=diskAttempt(id)
            val published=try { upload(peer,"$name.bin",payload,report,attachmentBytes,allowed,forceMetadata=attempt!=null) }
            catch(e:CancellationException) { throw e }
            catch(e:Exception) {
                recordDiskAttempt(peer.id,id,attempt)
                throw e
            }
            if(!published) return false
            recordDiskAttempt(peer.id,id,attempt)
            updateProgress { markUploaded(it,setOf(id)) }
            receiveWake.trySend(Unit)
            return true
        } finally {
            sendingToDisk.update { it-id }
        }
    }

    private fun diskAttempt(id:String):Pair<String,Int?> {
        val saved=progress!!
        if(id !in saved.uploaded) return id to null
        val attempt=((saved.retryAttempts[id] ?: 0)+1).coerceAtMost(Int.MAX_VALUE-1)
        return diskBatchId("retry",listOf(id,attempt.toString())) to attempt
    }

    private fun recordDiskAttempt(peer:String,id:String,attempt:Int?) {
        if(attempt==null) return
        val now=ackClock()
        updateProgress { saved ->
            if(id !in saved.uploaded) return@updateProgress saved
            saved.copy(retryAttempts=saved.retryAttempts+(id to attempt),
                batchFallback=saved.batchFallback+(id to nextDiskAckCheck(now,attempt)))
        }
        nextAckRetry[peer]=now+60_000L
    }

    private fun markUploaded(saved:CloudProgress,ids:Set<String>):CloudProgress {
        val pending=ids.intersect(repo.state.value.outbox)
        val now=ackClock()
        val deadlines=pending.associateWith {
            if(it in saved.binarySmallPublished) now+20_000L else nextDiskAckCheck(now,saved.retryAttempts[it] ?: 0)
        }
        return saved.copy(uploaded=saved.uploaded+pending,batchFallback=saved.batchFallback+deadlines)
    }

    private suspend fun uploadTextBatch(peer:Peer,packets:List<Packet>) {
        val eligible=packets.filter { groupMailboxPublication(peer.id,listOf(requireNotNull(it.event)))?.invoke()!=false }
        if(eligible.isEmpty()) return
        val events=eligible.map { requireNotNull(it.event) }
        val orderedIds=events.map { it.id }
        val ids=orderedIds.toSet()
        val (name,attempt)=if(eligible.size==1) diskAttempt(orderedIds.single()) else diskBatchId("texts",orderedIds) to null
        val allowed=groupMailboxPublication(peer.id,events)
        val payload=if(eligible.size==1) CloudPayload(packet=eligible.single()) else CloudPayload(packets=eligible)
        sendingToDisk.update { it+ids }
        try {
            if(!upload(peer,"$name.bin",payload,mayPublish=allowed,forceMetadata=attempt!=null)) return
            if(attempt!=null) recordDiskAttempt(peer.id,orderedIds.single(),attempt)
            updateProgress { markUploaded(it,ids) }
            app.submarine.Diagnostics.info { "Disk text publication messages=${eligible.size}" }
            receiveWake.trySend(Unit)
        } catch(e:CancellationException) { throw e }
        catch(e:Exception) {
            if(attempt!=null) recordDiskAttempt(peer.id,orderedIds.single(),attempt)
            val retryAt=android.os.SystemClock.elapsedRealtime()+5_000
            for(id in ids) {
                attachmentRetry[id]=retryAt
                sendErrors[id]=safeError(e)
            }
        } finally { sendingToDisk.update { it-ids } }
    }
}

internal fun nextUnconfirmed(pending:List<Event>,uploaded:Set<String>,deadlines:Map<String,Long>,now:Long,allowedAt:Long):Event? {
    if(now<allowedAt) return null
    return pending.asSequence().filter { it.id in uploaded && (deadlines[it.id] ?: Long.MAX_VALUE)<=now }
        .minByOrNull { deadlines.getValue(it.id) }
}

private fun nextDiskAckCheck(now:Long,attempt:Int):Long =
    now+(DISK_ACK_RETRY_MS shl attempt.coerceIn(0,9))+Random.nextLong(0L,30_000L)

private fun diskBatchId(kind:String,ids:List<String>):String =
    java.util.UUID.nameUUIDFromBytes(("$kind/"+ids.joinToString("/")).encodeToByteArray()).toString()

private fun Event.canBatchDiskText():Boolean =
    kind==Kind.MESSAGE || isGroupWire("say") || isGroupWire("line") || isGroupWire("meshLine")

internal fun recentPacketRetryMs(attempt:Int):Long = when(attempt) {
    1 -> 1_000L
    2 -> 2_000L
    3 -> 4_000L
    4 -> 8_000L
    else -> 15_000L
}

internal fun urgentDiskText(events:List<Event>,now:Long):Event? {
    val oldest=events.firstOrNull() ?: return null
    // Keep draining the oldest events, but give a current message one separate slot.
    val recent=now-600_000L
    if(events.size<3 || oldest.timestamp>=now-120_000L) return null
    return events.lastOrNull { it.kind==Kind.MESSAGE && !it.isGroupInvitationNotice() && it.timestamp>=recent }
        ?: events.lastOrNull { it.canBatchDiskText() && !it.isGroupInvitationNotice() && it.timestamp>=recent }
}
