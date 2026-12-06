package app.submarine.net

import app.submarine.R.string as LocalizedStrings
import android.content.Context
import android.util.Base64
import app.submarine.core.*
import app.submarine.data.EncryptedFiles
import app.submarine.data.Repository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.time.OffsetDateTime
import java.util.concurrent.CopyOnWriteArrayList

private const val LIVE_PROFILE="00000000-0000-0000-0000-000000000000.bin"
internal const val MACRO_VALUES_FILE="macro-values.bin"

internal fun historyPacketTime(name:String,modified:String,cutoff:Long):Long? {
    if(cutoff<=0 || name==MACRO_VALUES_FILE || name==INTERNET_SIGNAL_FILE || name.startsWith("call-") || name.startsWith("ack-") || name.startsWith("00000000-")) return null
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
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val groupBlob:GroupBlobKey?=null)
@Serializable private data class GroupBlobUpload(val key:GroupBlobKey,val uploaded:Boolean=false)
@Serializable private data class CloudProgress(val uploaded: Set<String> = emptySet(),val received: Set<String> = emptySet(),val pendingAcks: Map<String,String> = emptyMap(),val purgedAttachments:Set<String> = emptySet())

/** Each account writes only app:/submarine-*; readers receive ciphertext through public links. */
class DiskTransport(private val context: Context,private val repo: Repository,private val direct: DirectTransport) {
    private val account=YandexAccount(context)
    private val api = DiskApi(account)
    private val files = EncryptedFiles(context)
    private val mutex = Mutex()
    private val receiveMutex = Mutex()
    private val quotaMutex = Mutex()
    private val macroMutex = Mutex()
    private val groupBlobMutex=Mutex()
    private var groupBlobRoot:String?=null
    private val macroSchedule = MacroRefreshSchedule()
    private val diskQuota=MutableStateFlow(DiskQuotaStatus())
    val quotaStatus=diskQuota.asStateFlow()
    private val progressLock = Any()
    private val receipts=DiskReceipts(context)
    private val archiveMutex=Mutex()
    private val historyArchive=DiskHistoryArchive(repo,api,receipts)
    private val scope = CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val internetSignals=java.util.concurrent.ConcurrentHashMap<String,InternetSignal>()
    private val internetRetryAt=mutableMapOf<String,Long>()
    private val internet=if(app.submarine.BuildConfig.GROUP_BOT) null else InternetMessages(context,repo,announce={ peer,signal ->
        internetSignals[peer]=signal
        wake.trySend(Unit)
    },online=direct::internetLink)
    internal fun focusInternetChat(peer:String?) { internet?.focus(peer) }
    internal fun noteInternetTyping(peer:String,active:Boolean) { internet?.typing(peer,active) }
    private var job: Job? = null
    @Volatile private var progress: CloudProgress? = null
    private val signalQueue = CopyOnWriteArrayList<Pair<String,CallSignal>>()
    private val packetFailures = mutableMapOf<String,Int>()
    private val packetRetryAfter = mutableMapOf<String,Long>()
    private val retryAfter = mutableMapOf<String,Long>()
    private val failures = mutableMapOf<String,Int>()
    private val profileUploaded = java.util.concurrent.ConcurrentHashMap<String,String>()
    private val tintUploaded = java.util.concurrent.ConcurrentHashMap<String,Long>()
    private val sentOnline=java.util.concurrent.ConcurrentHashMap<String,Long>()
    private val profileJobs = java.util.concurrent.ConcurrentHashMap<String,Job>()
    private val profileLocks = java.util.concurrent.ConcurrentHashMap<String,Mutex>()
    private val profileRetryAt = java.util.concurrent.ConcurrentHashMap<String,Long>()
    private val liveProfileModified=mutableMapOf<String,String>()
    private val profileReadAt = mutableMapOf<String,Long>()
    private val macroRead=mutableMapOf<String,Pair<String,Long>>()
    private val macroUploaded=java.util.concurrent.ConcurrentHashMap<String,MacroPublication>()
    private val knownRoots = mutableSetOf<String>()
    private val attachmentRetry = java.util.concurrent.ConcurrentHashMap<String,Long>()
    private val attachmentJobs = java.util.concurrent.ConcurrentHashMap<String,Job>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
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
                        inventory[peer]=files.filter { (name,time) ->
                            peer.id+":"+name !in receipts && historyPacketTime(name,time,cutoff)!=null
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
                            files.keys.count { peer.id+":"+it !in receipts }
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
        attachmentRetry.remove(id); retryAfter.remove(event.chatId); wake.trySend(Unit)
    }
    suspend fun cancelEvent(id:String) = mutex.withLock {
        val event=repo.state.value.events.find { it.id==id } ?: return@withLock
        attachmentJobs[event.chatId+":"+id]?.cancelAndJoin()
        if(id !in uploaded.value) repo.cancelOutgoing(id)
        attachmentRetry.remove(id); sendErrors.remove(id)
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
        knownRoots.clear(); sentOnline.clear(); liveProfileModified.clear(); profileReadAt.clear(); macroRead.clear(); macroUploaded.clear(); attachmentRetry.clear()
        profileUploaded.clear(); tintUploaded.clear(); signalQueue.clear(); retryAfter.clear(); failures.clear()
        updateProgress { CloudProgress() }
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
        internetRetryAt.remove(id)
        profileUploaded.remove(id)
        attachmentJobs.filterKeys { it.startsWith(id+":") }.values.forEach { it.cancelAndJoin() }
        signalQueue.removeIf { it.first == id }
        val ids = repo.state.value.events.filter { it.chatId == id }.map { it.id }.toSet()
        repo.removePeer(id,history)
        updateProgress { it.copy(uploaded = it.uploaded-ids,pendingAcks = it.pendingAcks.filterKeys { key -> !key.startsWith(id+":") }) }
    } }
    fun signal(peer: String,signal: CallSignal) {
        signalQueue.removeIf { !validCallSignal(it.second) }
        check(signalQueue.size < 256) { "Очередь вызова заполнена" }
        signalQueue.add(peer to signal)
        wake.trySend(Unit)
    }
    fun discardCall(peer: String,id: String) { signalQueue.removeIf { it.first == peer && it.second.callId == id } }
    @Synchronized fun start() {
        if(job?.isActive == true) return
        job = scope.launch {
            coroutineScope {
                launch {
                    while(isActive) {
                        refreshDiskQuota()
                        delay(15*60*1000L)
                    }
                }
                launch {
                    while(isActive) {
                        delay(5*60*1000L)
                        if(!repo.ready.value || historyRestore.value?.running==true || !account.isSignedIn() || api.rateLimitRemainingMillis()>0L ||
                            diskQuota.value.level in setOf(DiskQuotaLevel.CRITICAL,DiskQuotaLevel.FULL)) continue
                        try {
                            archiveMutex.withLock {
                                loadProgress()
                                historyArchive.backup()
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
                    repo.state.map { it.internetMessages }.distinctUntilChanged().collectLatest { enabled ->
                        if(!enabled) {
                            internetSignals.clear()
                            internet?.stop()
                        } else coroutineScope {
                            launch {
                                app.submarine.BackgroundConnection.visibleState.collect { visible ->
                                    internet?.visibilityChanged(visible)
                                    if(visible) wake.trySend(Unit)
                                }
                            }
                            while(isActive) {
                                internet?.tick(progress?.uploaded.orEmpty())
                                delay(1_000)
                            }
                        }
                    }
                }
                val receiver = launch {
                    combine(app.submarine.BackgroundConnection.visibleState,repo.state.map { it.backgroundPollSeconds }.distinctUntilChanged()) { visible, seconds ->
                        if(visible || seconds<=2) 1500L else seconds.coerceAtMost(60)*1000L
                    }.distinctUntilChanged().collectLatest { limit ->
                        var interval=1500L
                        while(isActive) {
                            val before=receipts.revision
                            receiveOnce()
                            if(receipts.revision != before || repo.state.value.outbox.isNotEmpty()) interval=1500L
                            delay(maxOf(interval, api.rateLimitRemainingMillis()))
                            interval=minOf(limit,interval*2)
                        }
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
                    withTimeoutOrNull(maxOf(2000L, api.rateLimitRemainingMillis())) { wake.receive() }
                } } finally { observer.cancel(); receiver.cancel() }
            }
        }
    }
    @Synchronized fun stop() {
        job?.cancel()
        job = null
        internet?.stop()
        internetSignals.clear()
        profileJobs.values.forEach { it.cancel() }
        attachmentJobs.values.forEach { it.cancel() }
    }
    suspend fun stopAndJoin() {
        val active = job; stop(); active?.join()
        profileJobs.values.toList().forEach { it.cancelAndJoin() }
        attachmentJobs.values.toList().forEach { it.cancelAndJoin() }
    }
    private fun loadProgress() = synchronized(progressLock) {
        if(progress == null) progress = if(files.exists("cloud-progress")) codec.decodeFromString<CloudProgress>(files.read("cloud-progress").toString(Charsets.UTF_8)) else CloudProgress()
        val saved=progress!!
        val path=repo.state.value.diskPath
        if(path.isNotEmpty()) {
            receipts.open(path,saved.received)
            if(saved.received.isNotEmpty()) {
                val migrated=saved.copy(received=emptySet())
                files.write("cloud-progress",codec.encodeToString(migrated).toByteArray())
                progress=migrated
            }
        }
        uploaded.value = progress!!.uploaded
    }
    private fun updateProgress(change: (CloudProgress) -> CloudProgress) = synchronized(progressLock) {
        loadProgress()
        val next = change(progress!!)
        files.write("cloud-progress",codec.encodeToString(next).toByteArray()); progress = next; uploaded.value = next.uploaded
    }
    suspend fun syncOnce() { sendOnce(); receiveOnce() }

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


    internal suspend fun checkAppDiskUsage():DiskAppUsage = api.appUsage()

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
            val critical=full || before?.level in setOf(DiskQuotaLevel.CRITICAL,DiskQuotaLevel.FULL)
            if(manualCleanup || (critical && repo.state.value.cleanDiskCopiesAtQuota)) {
                cleaning=true
                val removed=cleanDeliveredDiskCopies()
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

    private suspend fun cleanDeliveredDiskCopies():Int = mutex.withLock {
        val state=repo.state.value
        val owner=repo.identity.id
        val prefix="app:/submarine-"
        if(!state.diskPath.startsWith(prefix) || !validId(state.diskPath.removePrefix(prefix))) return@withLock 0
        loadProgress()
        val peers=state.peers.mapTo(hashSetOf()) { it.id }
        val edited=state.events.asSequence().filter { it.kind==Kind.EDIT && it.origin==owner }
            .mapTo(hashSetOf()) { it.chatId to it.messageId }
        val now=System.currentTimeMillis()
        val candidates=state.events.asSequence().filter { it.chatId in peers && it.id !in progress!!.purgedAttachments }
            .filter { eligibleDiskAttachmentCopy(it,owner,state.delivered,state.outbox,now) && (it.chatId to it.messageId) !in edited }
            .sortedBy { it.timestamp }.take(12).toList()
        var removed=0
        for(event in candidates) {
            if(removed>=4) break
            if(!repo.hasIntactVaultAttachment(owner,requireNotNull(event.attachment))) continue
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
                if(removed>=4) break
                if(copies.all { it.id in progress!!.purgedAttachments } || copies.any {
                    it.id !in state.delivered || it.id in state.outbox || it.timestamp !in 1..(now-AGE_OF_COPY_MS)
                }) continue
                val file=requireNotNull(copies.first().attachment)
                if(!repo.hasIntactVaultAttachment(owner,file)) continue
                val root="${state.diskPath}/group-media"
                groupBlobMutex.withLock {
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
            for(peer in repo.state.value.peers.filter { it.diskUrl.isNotEmpty() }) {
                if((retryAfter[peer.id] ?: 0) > android.os.SystemClock.elapsedRealtime()) continue
                try { syncPeer(peer); failures.remove(peer.id); retryAfter.remove(peer.id) }
                catch(e: CancellationException) { throw e }
                catch(e: Exception) {
                    app.submarine.Diagnostics.warning { "send failed type=${e.javaClass.simpleName} detail=${safeError(e)}" }
                    status.value = "${peer.displayName}: ${safeError(e)}"
                    val count = ((failures[peer.id] ?: 0)+1).coerceAtMost(4); failures[peer.id] = count
                    retryAfter[peer.id] = android.os.SystemClock.elapsedRealtime()+minOf(15000L,1000L*(1L shl (count-1)))
                }
            }
        } catch(e: CancellationException) { throw e } catch(e: Exception) { status.value = safeError(e) }
    } }
    private suspend fun receiveOnce() = receiveMutex.withLock { withContext(Dispatchers.IO) {
        if(!repo.ready.value || repo.state.value.diskUrl.isEmpty() || api.rateLimitRemainingMillis() > 0) return@withContext
        try { loadProgress() } catch(e: Exception) { status.value = safeError(e); return@withContext }
        for(peer in repo.state.value.peers.filter { it.diskUrl.isNotEmpty() }) {
            try { receivePeer(peer) }
            catch(e: CancellationException) { throw e }
            catch(e: Exception) {
                app.submarine.Diagnostics.warning { "receive failed type=${e.javaClass.simpleName} detail=${safeError(e)}" }
                status.value = "${peer.displayName}: ${safeError(e)}"
            }
        }
    } }
    private fun safeError(e: Exception) = when(e) {
        is java.net.SocketTimeoutException -> "Диск не ответил вовремя; очередь сохранена"
        is java.net.UnknownHostException -> "Нет доступа к Диску; очередь сохранена"
        is IllegalStateException -> e.message?.takeIf { it.startsWith("Диск:") || it.startsWith("Сначала") || it.startsWith("Срок входа") } ?: "Обмен приостановлен; очередь сохранена"
        else -> "Не удалось подтвердить или получить данные; очередь сохранена"
    }
    private suspend fun upload(peer: Peer,name: String,payload: CloudPayload) {
        val root = repo.state.value.diskPath+"/"+pair(repo.identity.id,peer.id)
        val compressed = java.io.ByteArrayOutputStream().also { output -> java.util.zip.DeflaterOutputStream(output).use { it.write(codec.encodeToString(payload).toByteArray()) } }.toByteArray()
        if(name==LIVE_PROFILE || name==MACRO_VALUES_FILE || name==INTERNET_SIGNAL_FILE) {
            api.upload("$root/$name",repo.cloudCrypto.encrypt(peer,compressed))
            return
        }
        val cacheKey = "upload-"+digest("${repo.state.value.diskPath}:${peer.id}:$name".toByteArray())
        val envelope = if(files.exists(cacheKey)) files.read(cacheKey) else repo.cloudCrypto.encrypt(peer,compressed).also {
            if(it.size <= 16_384) files.write(cacheKey,it)
        }
        val started = if(app.submarine.Diagnostics.enabled.value) android.os.SystemClock.elapsedRealtime() else 0L
        try {
            if(envelope.size <= 16_384) api.uploadSmall("$root/$name",envelope) else api.upload("$root/$name",envelope)
            files.delete(cacheKey)
            app.submarine.Diagnostics.info { "upload ok bytes=${envelope.size} ms=${android.os.SystemClock.elapsedRealtime()-started}" }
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
    private suspend fun listIncoming(peer:Peer):Map<String,String> {
        val timestamps=mutableMapOf<String,String>()
        api.list(peer.diskUrl,"/"+pair(peer.id,repo.identity.id)) { name,time -> timestamps[name]=time }
        return timestamps
    }

    private suspend fun groupBlobFor(event:Event):GroupBlobKey = groupBlobMutex.withLock {
        val wire=codec.decodeFromString<GroupWire>(event.text)
        val line=requireNotNull(wire.line)
        val file=requireNotNull(event.attachment)
        val root=repo.state.value.diskPath+"/group-media"
        val record=groupBlobRecord(root,line.id,file.sha256)
        val saved=if(files.exists(record)) codec.decodeFromString<GroupBlobUpload>(files.read(record).decodeToString())
            else GroupBlobUpload(GroupBlobKey.create()).also { files.write(record,codec.encodeToString(it).encodeToByteArray()) }
        require(validId(line.id))
        if(!saved.uploaded) {
            if(groupBlobRoot!=root) {
                api.mkdir(root)
                groupBlobRoot=root
            }
            val bytes=repo.attachmentBytes(repo.identity.id,file)
            api.upload("$root/${line.id}.bin",saved.key.encrypt(wire.group,line.id,repo.identity.id,file,bytes))
            files.write(record,codec.encodeToString(saved.copy(uploaded=true)).encodeToByteArray())
        }
        check(root==repo.state.value.diskPath+"/group-media")
        saved.key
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
        val encrypted=api.download(peer.diskUrl,"/group-media/${line.id}.bin",maxBytes=file.size+16)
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

    private suspend fun receivePeer(peer:Peer,inventory:Map<String,String>?=null,stored:(Boolean)->Unit={}) {
        val remote = "/"+pair(peer.id,repo.identity.id)
        val state=repo.state.value
        val selected=state.diskHistoryContacts[peer.id]
        val cutoff=selected ?: state.diskHistoryCutoff
        val historyOnly=inventory!=null
        val timestamps=try { inventory ?: listIncoming(peer) } catch(e: IllegalStateException) {
            if(e is DiskHttpException && e.status == 404 && !historyOnly) {
                status.value = "${peer.displayName}: ожидаем встречное приглашение"
                return
            }
            throw e
        }
        val names=timestamps.keys.toList()

        val currentProfiles=currentCloudProfileFiles(names,timestamps)
        val modified=timestamps[LIVE_PROFILE].orEmpty()
        val historic=names.mapNotNull { name ->
            val marker=peer.id+":"+name
            if(marker in receipts) null else
                historyPacketTime(name,timestamps[name].orEmpty(),cutoff)?.let { name to it }
        }.toMap()
        val historicalBatch=historic.entries.takeIf {
            historyOnly || selected!=null && peer.id !in state.diskHistoryPending
        }.orEmpty().sortedBy { it.value }.asSequence()
            .filter { (packetRetryAfter[peer.id+":"+it.key] ?: 0L)<=android.os.SystemClock.elapsedRealtime() }
            .take(if(historyOnly) 8 else 4).map { it.key }.toList()
        val pendingNames = names.filter {
            val marker = peer.id+":"+it
            if(it==MACRO_VALUES_FILE || it==INTERNET_SIGNAL_FILE) {
                if(it==INTERNET_SIGNAL_FILE && (internet==null || !state.internetMessages || !app.submarine.BackgroundConnection.visible)) return@filter false
                val revision=timestamps[it].orEmpty()
                val last=macroRead[marker]
                return@filter (last==null || if(revision.isEmpty()) last.second<=android.os.SystemClock.elapsedRealtime() else last.first!=revision) &&
                    (packetRetryAfter[marker] ?: 0L)<=android.os.SystemClock.elapsedRealtime()
            }
            it !in historic && (!it.startsWith("00000000-") || it in currentProfiles) &&
            (it!=LIVE_PROFILE || modified.isEmpty() || liveProfileModified[peer.id]!=modified) &&
            (it.startsWith("00000000-0000-0000-0000-000000000000.") || marker !in receipts) &&
                (packetRetryAfter[marker] ?: 0L) <= android.os.SystemClock.elapsedRealtime()
        }.sortedBy { when { it.startsWith("call-0-") -> 0; it.startsWith("call-") -> 1; it==INTERNET_SIGNAL_FILE -> 2; it==MACRO_VALUES_FILE -> 4; it.startsWith("00000000-") -> 5; else -> 3 } }.take(16)
        val batch=if(historyOnly) historicalBatch else pendingNames+historicalBatch
        val prefetched=if(historyOnly && batch.isNotEmpty()) prefetchHistory(peer,remote,batch) else emptyMap()
        for(name in batch) {
            try {
                val marker = peer.id+":"+name
                val profile = name.startsWith("00000000-")
                if(!profile && name!=MACRO_VALUES_FILE && name!=INTERNET_SIGNAL_FILE && marker in receipts) continue
                if(name==LIVE_PROFILE && modified.isEmpty() && (profileReadAt[peer.id] ?: 0L) > android.os.SystemClock.elapsedRealtime()) continue
                val bytes = prefetched[name] ?: if(historyOnly) error("Пакет истории не загружен") else api.download(peer.diskUrl,"$remote/$name")
                val compressed = repo.cloudCrypto.decrypt(peer,bytes)
                val plain = java.io.ByteArrayOutputStream()
                java.util.zip.InflaterInputStream(java.io.ByteArrayInputStream(compressed)).use { input -> val buffer = ByteArray(16384); while(true) { val n = input.read(buffer); if(n < 0) break; require(plain.size()+n <= MAX_FRAME); plain.write(buffer,0,n) } }
                val payload = transportCodec.decodeFromString<CloudPayload>(plain.toString("UTF-8"))
                if(name==INTERNET_SIGNAL_FILE) {
                    if(internet?.accept(peer.id,requireNotNull(payload.internet))!=true) continue
                    macroRead[marker]=timestamps[name].orEmpty() to (android.os.SystemClock.elapsedRealtime()+60_000)
                    packetFailures.remove(marker)
                    packetRetryAfter.remove(marker)
                    continue
                }
                require(payload.ack != null || payload.packet != null)
                require(payload.packet == null || payload.packet.version == 1)
                var restoredMessage=false
                payload.ack?.let { id ->
                    require(validId(id))
                    repo.state.value.events.find { it.id == id && it.origin == repo.identity.id && it.chatId == peer.id }?.let { event ->
                        repo.acknowledge(event)
                        // Cleanup must not hold up receiving the next message or its delivery receipt.
                        // Keep acknowledged ciphertext until explicit folder cleanup; concurrent subtree deletes lock active writes (HTTP 423).
                        updateProgress { it.copy(uploaded = it.uploaded-id) }
                    }
                }
                payload.packet?.let { rawPacket ->
                    val packet=readGroupBlob(peer,rawPacket,payload.groupBlob)
                    val tint=if(!profile && packet.event==null && packet.call==null) parseNickTint(packet.data) else null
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
                    val ack = if(tint==null) repo.receive(peer.id,packet,publishedAt)
                        else { if(publishedAt==null) repo.receiveNickTint(peer.id,tint); null }
                    if(ack!=null) restoredMessage=newHistoryMessage || groupLine?.let { (group,id) ->
                        repo.state.value.groups.find { it.id==group }?.lines?.any { it.id==id }==true
                    }==true
                    if(!app.submarine.BuildConfig.GROUP_BOT) packet.callWithInvitation()?.let { if(validCallSignal(it)) { direct.acceptCloudSignal(peer.id,it); app.submarine.Diagnostics.info { "call received kind=${it.kind} ageMs=${System.currentTimeMillis()-it.createdAt}" } } }
                    if(ack != null) { updateProgress { it.copy(pendingAcks = it.pendingAcks+(marker to ack)) }; wake.trySend(Unit) }
                }
                packetFailures.remove(marker)
                packetRetryAfter.remove(marker)
                if(name==LIVE_PROFILE) liveProfileModified[peer.id]=modified
                if(name==LIVE_PROFILE) profileReadAt[peer.id] = android.os.SystemClock.elapsedRealtime()+60_000
                if(name==MACRO_VALUES_FILE) macroRead[marker]=timestamps[name].orEmpty() to (android.os.SystemClock.elapsedRealtime()+60_000)
                else if(!name.startsWith("00000000-0000-0000-0000-000000000000.")) receipts.record(marker)
                if(name in historic) stored(restoredMessage)
            } catch(e: CancellationException) { throw e } catch(e: Exception) { app.submarine.Diagnostics.warning { "packet read failed type=${e.javaClass.simpleName} detail=${safeError(e)}" }; val key=peer.id+":"+name; val attempt=((packetFailures[key] ?: 0)+1).coerceAtMost(6); packetFailures[key]=attempt; packetRetryAfter[key] = android.os.SystemClock.elapsedRealtime()+(1000L shl attempt); status.value = "Один из пакетов ещё не подтверждён; остальные сообщения продолжают обрабатываться" }
        }
    }
    private suspend fun syncPeer(peer: Peer) {
        val own = repo.state.value
        val publishedStatus=own.publishedStatus()
        val root = own.diskPath+"/"+pair(repo.identity.id,peer.id)
        if(root !in knownRoots) { api.mkdir(root); knownRoots.add(root) }
        signalQueue.removeIf { !validCallSignal(it.second) }
        for(entry in signalQueue.filter { it.first == peer.id }.take(4)) {
            val priority = when(entry.second.kind) { CallSignalKind.OFFER,CallSignalKind.ANSWER -> 0; CallSignalKind.ICE -> 1; else -> 2 }
            upload(peer,"call-$priority-${entry.second.id}.bin",CloudPayload(packet = Packet(name = own.name,status = publishedStatus,call = entry.second,data=entry.second.sharedInvite?.wireData())))
            app.submarine.Diagnostics.info { "call sent kind=${entry.second.kind} ageMs=${System.currentTimeMillis()-entry.second.createdAt}" }
            signalQueue.remove(entry)
        }
        for((marker,id) in progress!!.pendingAcks.filterKeys { it.startsWith(peer.id+":") && (attachmentRetry[it] ?: 0L)<=android.os.SystemClock.elapsedRealtime() }.entries.take(4)) {
            if(signalQueue.any { it.first == peer.id }) { wake.trySend(Unit); break }
            if((attachmentRetry[marker] ?: 0L)>android.os.SystemClock.elapsedRealtime()) continue
            try { upload(peer,"ack-$id.bin",CloudPayload(ack = id)) }
            catch(e:CancellationException){throw e}
            catch(e:Exception){attachmentRetry[marker]=android.os.SystemClock.elapsedRealtime()+10_000;continue}
            attachmentRetry.remove(marker)
            updateProgress { it.copy(pendingAcks = it.pendingAcks-marker) }
        }
        for(event in own.events.filter { it.chatId == peer.id && it.id in own.outbox && it.id !in progress!!.uploaded }.filter { it.attachment == null && (attachmentRetry[it.id] ?: 0L) <= android.os.SystemClock.elapsedRealtime() }.take(2)) {
            if(signalQueue.any { it.first == peer.id }) { wake.trySend(Unit); break }
            if(event.id !in repo.state.value.outbox || (own.internetMessages && internet?.dispatch(peer.id,event)==true)) continue
            try {
            val data = event.attachment?.let { Base64.encodeToString(repo.attachmentBytes(repo.identity.id,it),Base64.NO_WRAP) }
            upload(peer,"${event.id}.bin",CloudPayload(packet = Packet(name = own.name,status = publishedStatus,event = event,data = data)))
            updateProgress { it.copy(uploaded = it.uploaded+event.id) }
            } catch(e: CancellationException) { throw e } catch(e: Exception) { sendErrors[event.id]=safeError(e); attachmentRetry[event.id] = android.os.SystemClock.elapsedRealtime()+5_000; knownRoots.remove(root); status.value = "Вложение или пакет ждёт доступа к файловым серверам Диска" }
        }
        internetSignals[peer.id]?.let { signal ->
            if(!own.internetMessages || !signal.valid()) internetSignals.remove(peer.id,signal)
            else if((internetRetryAt[peer.id] ?: 0L)<=android.os.SystemClock.elapsedRealtime()) try {
                upload(peer,INTERNET_SIGNAL_FILE,CloudPayload(internet=signal))
                app.submarine.Diagnostics.info { "direct messages: sent ${if(signal.offer) "offer" else "answer"} via Disk" }
                internetSignals.remove(peer.id,signal)
                internetRetryAt.remove(peer.id)
            } catch(e:CancellationException) { throw e }
            catch(e:Exception) {
                app.submarine.Diagnostics.warning { "direct messages: signaling upload failed (${(e as? DiskHttpException)?.status ?: e.javaClass.simpleName})" }
                internetRetryAt[peer.id]=android.os.SystemClock.elapsedRealtime()+15_000
            }
        }
        // Receive messages/call offers before attempting a potentially blocked large upload.
        if(signalQueue.none { it.first==peer.id } && attachmentJobs.count { it.key.startsWith(peer.id+":") && it.value.isActive } < 2) own.events.firstOrNull {
            it.chatId == peer.id && it.attachment != null && attachmentJobs[peer.id+":"+it.id]?.isActive != true && it.id in own.outbox && it.id !in progress!!.uploaded &&
                (attachmentRetry[it.id] ?: 0L) <= android.os.SystemClock.elapsedRealtime()
        }?.let { event ->
            val key=peer.id+":"+event.id
            val worker=scope.launch(start=CoroutineStart.LAZY) {
                try {
                    val blob=if(event.isGroupWire("meshLine")) groupBlobFor(event) else null
                    val data=if(blob==null) Base64.encodeToString(repo.attachmentBytes(repo.identity.id,event.attachment!!),Base64.NO_WRAP) else null
                    if(event.id !in repo.state.value.outbox) return@launch
                    upload(peer,"${event.id}.bin",CloudPayload(packet = Packet(name = own.name,status = publishedStatus,event = event,data = data),groupBlob=blob))
                    if(event.id in repo.state.value.outbox) updateProgress { it.copy(uploaded = it.uploaded+event.id) }
                    sendErrors.remove(event.id); attachmentRetry.remove(event.id); wake.trySend(Unit)
                } catch(e: CancellationException) { throw e }
                catch(e: Exception) { sendErrors[event.id]=safeError(e); attachmentRetry[event.id] = android.os.SystemClock.elapsedRealtime()+60_000 }
            }
            attachmentJobs[key]=worker
            worker.invokeOnCompletion { attachmentJobs.remove(key,worker) }
            worker.start()
        }
        val statusTime=own.statusActivity[repo.identity.id]?.toString()
        val pulse=repo.onlineAt
        val needsPulse=own.keepOnline && pulse>(sentOnline[peer.id] ?: 0L) && System.currentTimeMillis()-pulse in 0L..180_000L
        val persistentStatus=own.renderLegacyStatus(own.status).renderMacros(emptyMap()).text.take(80)
        val profileKey = digest("${own.name}\n${persistentStatus}\n${own.avatar}${statusTime?.let { "\n$it" }.orEmpty()}".toByteArray())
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
}
