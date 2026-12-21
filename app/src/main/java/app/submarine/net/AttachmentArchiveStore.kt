package app.submarine.net

import app.submarine.core.MAX_ATTACHMENT
import app.submarine.core.MAX_ENVELOPE
import app.submarine.core.validId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.security.GeneralSecurityException
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private val objectId=Regex("[a-f0-9]{64}")

@Serializable internal data class ArchivedAttachment(
    val root:String,val name:String,val sha256:String,val size:Int,
    val envelopeHash:String="",val envelopeSize:Int=0,val unreferencedSince:Long=0
) {
    val verified get() = objectId.matches(envelopeHash) && envelopeSize in 1..MAX_ENVELOPE
    internal fun validate() {
        require(root.startsWith("app:/submarine-") && root.endsWith("-attachments-v1"))
        require(validId(root.removePrefix("app:/submarine-").removeSuffix("-attachments-v1")))
        require(objectId.matches(name) && objectId.matches(sha256) && size in 1..MAX_ATTACHMENT)
    }
}

internal fun archiveObjectName(secret:ByteArray,sha256:String):String {
    require(objectId.matches(sha256))
    val mac=Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(secret,"HmacSHA256"))
    return mac.doFinal("submarine-attachment-archive-v1\n$sha256".toByteArray())
        .joinToString("") { "%02x".format(it.toInt() and 255) }
}

internal data class ArchiveMetadata(val size:Int,val sha256:String?)

internal interface AttachmentArchiveStorage {
    suspend fun mkdir(path:String)
    suspend fun createExclusiveDirectory(path:String):Boolean
    suspend fun directoryExists(path:String):Boolean
    suspend fun hasChildren(path:String):Boolean
    suspend fun metadata(path:String):ArchiveMetadata?
    suspend fun upload(path:String,bytes:ByteArray)
    suspend fun download(path:String):ByteArray
    suspend fun remove(path:String)
}

/** Separate private Disk objects. A reference is committed before the device can evict its copy. */
internal class AttachmentArchiveStore(private val storage:AttachmentArchiveStorage,
    private val encrypt:(String,ByteArray)->ByteArray,private val decrypt:(String,ByteArray)->ByteArray) {
    private fun blob(record:ArchivedAttachment)="${record.root}/blobs/${record.name}.bin"
    private fun referenceRoot(record:ArchivedAttachment)="${record.root}/refs/${record.name}"
    private fun binding(record:ArchivedAttachment)="attachment-v1:${record.name}"

    private fun intact(record:ArchivedAttachment,bytes:ByteArray):Boolean =
        bytes.size==record.size && digest(bytes)==record.sha256

    private suspend fun <T> locked(record:ArchivedAttachment,owner:String,action:suspend ()->T):T {
        record.validate()
        require(validId(owner))
        storage.mkdir(record.root)
        storage.mkdir("${record.root}/blobs")
        storage.mkdir("${record.root}/refs")
        storage.mkdir("${record.root}/locks")
        val lock="${record.root}/locks/${record.name}"
        val created=storage.createExclusiveDirectory(lock)
        if(!created && !storage.directoryExists("$lock/$owner"))
            error("Архив вложения занят другим устройством. Повторите позже.")
        try {
            storage.mkdir("$lock/$owner")
            return action()
        } finally {
            withContext(NonCancellable) { runCatching { storage.remove(lock) } }
        }
    }

    suspend fun backup(record:ArchivedAttachment,owner:String,plain:ByteArray):ArchivedAttachment {
        require(intact(record,plain))
        return locked(record,owner) {
            val references=referenceRoot(record)
            storage.mkdir(references)
            storage.mkdir("$references/$owner")
            val path=blob(record)
            val metadata=storage.metadata(path)
            if(record.verified && metadata?.sha256==record.envelopeHash && metadata?.size==record.envelopeSize)
                return@locked record.copy(unreferencedSince=0)
            if(metadata!=null) {
                // A previous attempt or another installation may have uploaded this content.
                val envelope=storage.download(path)
                val reusable=try { intact(record,decrypt(binding(record),envelope)) }
                catch(e:CancellationException) { throw e }
                catch(_:GeneralSecurityException) { false }
                catch(_:IllegalArgumentException) { false }
                if(reusable) return@locked record.copy(envelopeHash=digest(envelope),envelopeSize=envelope.size,unreferencedSince=0)
            }
            val envelope=encrypt(binding(record),plain)
            val hash=digest(envelope)
            storage.upload(path,envelope)
            val committed=storage.metadata(path) ?: error("Диск не подтвердил резервную копию")
            check(committed.size==envelope.size)
            if(committed.sha256==null) check(digest(storage.download(path))==hash)
            else check(committed.sha256==hash)
            record.copy(envelopeHash=hash,envelopeSize=envelope.size,unreferencedSince=0)
        }
    }

    suspend fun restore(record:ArchivedAttachment):ByteArray {
        record.validate()
        check(record.verified)
        val bytes=decrypt(binding(record),storage.download(blob(record)))
        check(intact(record,bytes)) { "Резервная копия вложения повреждена" }
        return bytes
    }

    suspend fun isVerified(record:ArchivedAttachment):Boolean {
        record.validate()
        if(!record.verified) return false
        val metadata=storage.metadata(blob(record)) ?: return false
        return metadata.size==record.envelopeSize && metadata.sha256==record.envelopeHash
    }

    suspend fun forget(record:ArchivedAttachment,owner:String) = locked(record,owner) {
        val refs=referenceRoot(record)
        storage.remove("$refs/$owner")
        if(!storage.hasChildren(refs)) {
            storage.remove(blob(record))
            storage.remove(refs)
        }
    }
}

internal class YandexAttachmentArchiveStorage(private val api:DiskApi,private val mayTransfer:()->Boolean,
    private val mayUpload:()->Boolean):AttachmentArchiveStorage {
    override suspend fun mkdir(path:String)=api.mkdir(path)

    override suspend fun createExclusiveDirectory(path:String):Boolean = try {
        api.api("PUT","/resources",mapOf("path" to path))
        true
    } catch(e:DiskHttpException) {
        if(e.status==409) false else throw e
    }

    override suspend fun directoryExists(path:String):Boolean = try {
        val result=api.api("GET","/resources",mapOf("path" to path,"fields" to "type"))
        check(result.optString("type")=="dir")
        true
    } catch(e:DiskHttpException) {
        if(e.status==404) false else throw e
    }

    override suspend fun hasChildren(path:String):Boolean = try {
        val items=api.api("GET","/resources",mapOf("path" to path,"limit" to "1")).getJSONObject("_embedded")
        items.getJSONArray("items").length()>0 || items.optInt("total",0)>0
    } catch(e:DiskHttpException) {
        if(e.status==404) false else throw e
    }

    override suspend fun metadata(path:String):ArchiveMetadata? = try {
        val item=api.api("GET","/resources",mapOf("path" to path,"fields" to "type,size,sha256"))
        check(item.optString("type")=="file")
        val size=item.getLong("size")
        check(size in 1..MAX_ENVELOPE.toLong())
        ArchiveMetadata(size.toInt(),item.optString("sha256").takeIf { objectId.matches(it) })
    } catch(e:DiskHttpException) {
        if(e.status==404) null else throw e
    }

    override suspend fun upload(path:String,bytes:ByteArray) {
        check(api.uploadIf(path,bytes,allowed=mayUpload)) { "Архивирование отложено до завершения приоритетного обмена" }
    }

    override suspend fun download(path:String):ByteArray {
        check(mayTransfer()) { "Восстановление вложения отложено до завершения установки звонка" }
        return api.downloadHistory(path,MAX_ENVELOPE)
    }

    override suspend fun remove(path:String)=api.remove(path)
}
