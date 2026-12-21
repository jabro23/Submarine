package app.submarine.data

import app.submarine.core.Attachment
import app.submarine.core.VaultState
import app.submarine.core.codec
import app.submarine.core.newId
import app.submarine.core.validId
import app.submarine.core.storagePressure
import app.submarine.net.ArchivedAttachment
import app.submarine.net.archiveObjectName
import app.submarine.net.digest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString

internal data class AttachmentVaultUsage(val localBytes:Long,val archivedBytes:Long,val archivedCount:Int)

/** The encrypted vault retains pending originals; verified archive objects are recoverable by hash. */
internal class AttachmentVaultManager(private val repo:Repository,private val files:EncryptedFiles) {
    private val maintenance=Mutex()
    private val io=Mutex()
    private val hashPattern=Regex("[a-f0-9]{64}")
    private val prefix get()="offload-record-${repo.identity.id}-"
    private val blobPrefix get()="file-offload-${repo.identity.id}-"
    private fun recordKey(hash:String)=prefix+hash
    private fun blobKey(hash:String)=blobPrefix+hash
    private val orphanPrefix get()="attachment-orphan-${repo.identity.id}-"
    private fun orphanKey(hash:String)=orphanPrefix+hash
    fun markReferenced(file:Attachment) {
        if(hashPattern.matches(file.sha256)) {
            val key=orphanKey(file.sha256)
            if(files.exists(key)) files.delete(key)
        }
    }

    fun localBytes()=files.recordNames("file-").sumOf(files::recordSize)

    suspend fun usage():AttachmentVaultUsage=withContext(Dispatchers.IO) {
        val records=records().filter { it.verified }
        AttachmentVaultUsage(localBytes(),records.sumOf { it.envelopeSize.toLong() },records.size)
    }

    private fun record(hash:String):ArchivedAttachment? {
        if(!hashPattern.matches(hash) || !files.exists(recordKey(hash))) return null
        return runCatching {
            codec.decodeFromString<ArchivedAttachment>(files.read(recordKey(hash)).decodeToString()).also {
                it.validate()
                require(it.sha256==hash)
            }
        }.getOrNull()
    }

    private fun records()=files.recordNames(prefix).mapNotNull { record(it.removePrefix(prefix)) }
    fun hasRecords()=files.recordNames(prefix).isNotEmpty()

    private fun save(record:ArchivedAttachment) {
        record.validate()
        files.write(recordKey(record.sha256),codec.encodeToString(record).encodeToByteArray())
    }

    fun hasArchived(file:Attachment)=record(file.sha256)?.let { it.verified && it.size==file.size }==true

    suspend fun verifiedOnDisk(file:Attachment):Boolean = withContext(Dispatchers.IO) {
        val saved=record(file.sha256)?.takeIf { it.verified && it.size==file.size } ?: return@withContext false
        try { repo.attachmentArchiveStore().isVerified(saved) }
        catch(e:CancellationException) { throw e }
        catch(_:Exception) { false }
    }

    private fun root(state:VaultState):String {
        require(state.diskPath.startsWith("app:/submarine-") && validId(state.diskPath.removePrefix("app:/submarine-")))
        return "${state.diskPath}-attachments-v1"
    }

    private fun pending(file:Attachment,state:VaultState):ArchivedAttachment {
        repo.cloudCrypto.publicKey() // Ensure the portable profile key exists.
        val secret=files.read("cloud-key-v1")
        val name=try { archiveObjectName(secret,file.sha256) } finally { secret.fill(0) }
        return ArchivedAttachment(root(state),name,file.sha256,file.size)
    }

    private fun owner():String {
        val key="offload-install-id"
        if(files.exists(key)) return files.read(key).decodeToString().also { require(validId(it)) }
        return newId().also { files.write(key,it.encodeToByteArray()) }
    }

    private fun readKey(key:String,file:Attachment,touch:Boolean=true):ByteArray? {
        if(!files.exists(key)) return null
        return runCatching {
            files.read(key).takeIf { it.size==file.size && digest(it)==file.sha256 }?.also { if(touch) files.touch(key) }
        }.getOrNull()
    }

    fun readLocal(author:String,file:Attachment,touch:Boolean=true):ByteArray? =
        readKey(VaultAttachment(author,file).key,file,touch) ?: readKey(blobKey(file.sha256),file,touch)

    suspend fun read(author:String,file:Attachment):ByteArray = withContext(Dispatchers.IO) {
        readLocal(author,file)?.let { return@withContext it }
        io.withLock {
            readLocal(author,file)?.let { return@withLock it }
            val profile=repo.identity.id
            val saved=record(file.sha256)?.takeIf { it.verified && it.size==file.size }
                ?: error("Локальная копия вложения недоступна")
            val bytes=repo.attachmentArchiveStore().restore(saved)
            check(repo.identity.id==profile)
            // A full device can still display the verified bytes without making the message disappear.
            runCatching { files.write(blobKey(file.sha256),bytes) }
            bytes
        }
    }

    suspend fun <T> protect(action:suspend ()->T):T=maintenance.withLock { action() }

    suspend fun collectUnused(manual:Boolean=false):Long=withContext(Dispatchers.IO) {
        if(maintenance.tryLock()) {
            try { sweepForgotten(manual) } finally { maintenance.unlock() }
        } else 0L
    }

    private fun orphanSince(hash:String,now:Long):Long {
        val key=orphanKey(hash)
        if(files.exists(key)) {
            runCatching { files.read(key).decodeToString().toLong() }.getOrNull()
                ?.takeIf { it in 1..now }?.let { return it }
        }
        files.write(key,now.toString().encodeToByteArray())
        return now
    }

    private fun collectLocalUnused(state:VaultState,manual:Boolean,needed:Long=0):Long {
        val now=System.currentTimeMillis()
        val policy=state.attachmentStoragePolicy
        val plan=attachmentVaultPlan(state,repo.identity.id)
        for(key in files.recordNames(orphanPrefix)) {
            if(key.removePrefix(orphanPrefix) in plan.referencedHashes) files.delete(key)
        }
        var saved=0L
        var operations=0
        val pressure=policy.phonePressure(localBytes(),repo.attachmentFreeBytes()) || manual || needed>0
        val groups=plan.unused.groupBy { it.file.sha256 }
        for((hash,refs) in groups) {
            if(!manual && operations>=32) break
            val newMarker=!files.exists(orphanKey(hash))
            val since=runCatching { orphanSince(hash,now) }.getOrNull() ?: continue
            if(newMarker) operations++
            val keys=refs.map { it.key }.distinct().filter(files::exists)+listOf(blobKey(hash)).filter(files::exists)
            if(keys.isEmpty()) continue
            if(!policy.autoCleanUnused && !manual && needed==0L) continue
            if(!policy.unusedEligible(since,now,pressure)) continue
            for(key in keys) {
                val size=files.recordSize(key)
                files.delete(key)
                if(!files.exists(key)) { saved+=size;operations++ }
            }
            if(needed>0 && saved>=needed) break
        }
        return saved
    }

    fun unusedEligible(file:Attachment,state:VaultState,pressure:Boolean):Boolean {
        val plan=attachmentVaultPlan(state,repo.identity.id)
        if(file.sha256 in plan.referencedHashes || plan.known.values.none { it.file.sha256==file.sha256 }) return false
        val key=orphanKey(file.sha256)
        val since=runCatching { files.read(key).decodeToString().toLong() }.getOrNull() ?: return false
        return state.attachmentStoragePolicy.unusedEligible(since,System.currentTimeMillis(),pressure)
    }

    /** Receive already owns its repository lock. Never wait for maintenance that might need it. */
    fun reclaimForIncoming(state:VaultState,needed:Long,commit:(VaultState)->Unit):Long {
        if(!maintenance.tryLock()) return 0L
        try {
            if(!io.tryLock()) return 0L
            try {
                var freed=collectLocalUnused(state,manual=true,needed=needed)
                if(freed>=needed || !state.attachmentStoragePolicy.emergencyEnabled) return freed
                var latest=state
                val now=System.currentTimeMillis()
                val candidates=emergencyAttachmentCandidates(state,repo.identity.id,now).mapNotNull { event ->
                    if(repo.attachmentChatActive(event.chatId)) return@mapNotNull null
                    val file=event.attachment ?: return@mapNotNull null
                    val key=VaultAttachment(event.origin,file).key
                    if(!files.exists(key) || now-files.lastModified(key)<ATTACHMENT_ORPHAN_GRACE_MS) null
                    else event to key
                }.sortedBy { files.lastModified(it.second) }
                for((event,key) in candidates) {
                    if(freed>=needed) break
                    if(repo.attachmentChatActive(event.chatId)) continue
                    val next=latest.copy(hiddenMessages=latest.hiddenMessages+event.id,
                        emergencyAttachmentDeletes=if(event.origin==repo.identity.id)
                            latest.emergencyAttachmentDeletes+event.id else latest.emergencyAttachmentDeletes)
                    // Commit the hidden message and durable deletion task before removing any bytes.
                    commit(next)
                    latest=next
                    val size=files.recordSize(key)
                    files.delete(key)
                    if(!files.exists(key)) freed+=size
                }
                return freed
            }
            finally { io.unlock() }
        } finally { maintenance.unlock() }
    }

    suspend fun cleanup(manual:Boolean,progress:(AttachmentCleanupProgress)->Unit={},batchLimit:Int=if(manual) Int.MAX_VALUE else 4):AttachmentCleanupResult =
        withContext(Dispatchers.IO) {
            if(!maintenance.tryLock()) return@withContext AttachmentCleanupResult(0,0,0,true)
            try { clean(manual,progress,batchLimit) } finally { maintenance.unlock() }
        }

    private suspend fun clean(manual:Boolean,progress:(AttachmentCleanupProgress)->Unit,batchLimit:Int):AttachmentCleanupResult {
        val state=repo.state.value
        val profile=repo.identity.id
        val plan=attachmentVaultPlan(state,repo.identity.id)
        val protectedHashes=plan.protectedKeys.mapNotNullTo(hashSetOf()) { plan.known[it]?.file?.sha256 }
        val protectedLocal=plan.protectedKeys.mapNotNull { plan.known[it] }
            .filter { files.exists(it.key) || files.exists(blobKey(it.file.sha256)) }
            .mapTo(hashSetOf()) { it.file.sha256 }
        val candidates=plan.known.values.filter { ref ->
            ref.file.sha256 in plan.referencedHashes && ref.file.sha256 !in protectedHashes
        }.groupBy { it.file.sha256 }
        val now=System.currentTimeMillis()
        val age=state.attachmentStoragePolicy.archiveAfterHours.toLong()*60*60*1000
        val limit=state.attachmentOriginalLimitMiB.toLong()*1024*1024
        val groups=candidates.entries.mapNotNull { (hash,refs) ->
            val local=refs.map { it.key }.distinct().filter(files::exists)+listOf(blobKey(hash)).filter(files::exists)
            if(local.isEmpty()) null else Triple(hash,refs,local)
        }.sortedBy { (_,_,keys) -> keys.minOf(files::lastModified) }
        var saved=0L
        var archived=0
        var interrupted=false
        var moreWork=false
        var remaining=localBytes()
        var processed=0
        var cachedState=state
        var cachedPlan=plan
        progress(AttachmentCleanupProgress(0,groups.size,0))
        for((hash,refs,keys) in groups) {
            if(repo.identity.id!=profile || repo.state.value.diskPath!=state.diskPath) { interrupted=true; break }
            if(archived>=batchLimit) { moreWork=true; break }
            if(manual && !repo.state.value.attachmentCleanupPending) break
            if(!manual && (age==0L || keys.none { now-files.lastModified(it)>=age }) &&
                (limit==0L || remaining<=limit) && !repo.attachmentStorageLow()) continue
            if(!repo.attachmentArchiveAvailable()) { interrupted=true; break }
            val file=refs.first().file
            val plain=keys.firstNotNullOfOrNull { readKey(it,file,touch=false) }
            if(plain==null) { processed++; continue }
            try {
                io.withLock {
                    val prior=record(hash)
                    check(prior==null || prior.size==file.size && prior.root==root(repo.state.value)) {
                        "Архив вложения относится к другой папке Диска"
                    }
                    val pending=prior ?: pending(file,repo.state.value)
                    // Pending metadata precedes the remote reference, allowing retry after interruption.
                    if(prior==null) save(pending)
                    val verified=repo.attachmentArchiveStore().backup(pending,owner(),plain)
                    check(repo.identity.id==profile && repo.state.value.diskPath==state.diskPath)
                    save(verified)
                    val freed=repo.withAttachmentStateLocked { latest ->
                        if(repo.identity.id!=profile || latest.diskPath!=state.diskPath) return@withAttachmentStateLocked 0L
                        if(latest.events!==cachedState.events || latest.groups!==cachedState.groups ||
                            latest.outbox!==cachedState.outbox || latest.delivered!==cachedState.delivered ||
                            latest.hiddenMessages!==cachedState.hiddenMessages) {
                            cachedPlan=attachmentVaultPlan(latest,repo.identity.id)
                        }
                        cachedState=latest
                        val current=cachedPlan
                        val inUse=current.protectedKeys.any { current.known[it]?.file?.sha256==hash }
                        if(inUse) 0L else keys.sumOf { key ->
                            val stillSame=key==blobKey(hash) || current.known[key]?.file?.sha256==hash
                            if(stillSame && files.exists(key)) {
                                val size=files.recordSize(key)
                                files.delete(key)
                                if(files.exists(key)) 0L else size
                            } else 0L
                        }
                    }
                    saved+=freed
                    remaining-=freed
                    archived++
                }
            } catch(e:CancellationException) { throw e }
            catch(_:Exception) { interrupted=true; break }
            finally { plain.fill(0) }
            processed++
            progress(AttachmentCleanupProgress(processed,groups.size,saved))
        }
        if(repo.identity.id==profile && repo.state.value.diskPath==state.diskPath)
            saved+=sweepForgotten(manual)
        else interrupted=true
        val retained=groups.count { (_,_,keys) -> keys.any(files::exists) }+protectedLocal.size
        return AttachmentCleanupResult(saved,archived,retained,interrupted,moreWork)
    }

    private suspend fun sweepForgotten(manual:Boolean):Long {
        val now=System.currentTimeMillis()
        val state=repo.state.value
        val policy=state.attachmentStoragePolicy
        val plan=attachmentVaultPlan(state,repo.identity.id)
        var freed=repo.withAttachmentStateLocked { latest -> collectLocalUnused(latest,manual) }
        var collected=0
        for(record in records()) {
            if(record.sha256 in plan.referencedHashes) {
                if(record.unreferencedSince!=0L) save(record.copy(unreferencedSince=0))
                continue
            }
            val since=orphanSince(record.sha256,now)
            if(record.unreferencedSince!=since) {
                save(record.copy(unreferencedSince=since))
                continue
            }
            if(!policy.autoCleanUnused && !manual) continue
            if(!policy.unusedEligible(record.unreferencedSince,now,manual || repo.attachmentDiskPressure() ||
                    policy.phonePressure(localBytes(),repo.attachmentFreeBytes())) ||
                !repo.attachmentArchiveAvailable()) continue
            if(!manual && collected>=4) break
            try {
                io.withLock {
                    if(record.sha256 in attachmentVaultPlan(repo.state.value,repo.identity.id).referencedHashes) return@withLock
                    if(!files.exists(orphanKey(record.sha256))) return@withLock
                    repo.attachmentArchiveStore().forget(record,owner())
                    val blob=blobKey(record.sha256)
                    freed+=files.recordSize(blob)
                    files.delete(blob)
                    files.delete(recordKey(record.sha256))
                    collected++
                }
            } catch(e:CancellationException) { throw e }
            catch(e:Exception) { if(manual) throw e else break }
        }
        return freed
    }
}
