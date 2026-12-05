package app.submarine.net

import app.submarine.core.Event
import app.submarine.core.Kind
import app.submarine.core.MAX_ATTACHMENT
import app.submarine.core.codec
import app.submarine.core.validId
import app.submarine.data.Repository
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.nio.ByteBuffer

private const val BATCH_SIZE=48
private const val MAX_BATCH_BYTES=5*1024*1024
private const val MAX_MEDIA_METADATA=128*1024
private const val MAX_MEDIA_BYTES=MAX_ATTACHMENT+MAX_MEDIA_METADATA+4096
private val batchFile=Regex("[a-f0-9]{64}-[a-f0-9]{64}\\.(bin|media)")

@Serializable internal data class TextHistoryEntry(val event:Event,val time:Long)

internal fun Event.isTextHistoryEvent()=kind!=Kind.GROUP && attachment==null && targetAuthor.length<=128

internal class DiskHistoryArchive(private val repo:Repository,private val api:DiskApi,private val receipts:DiskReceipts) {
    private fun archived(id:String)="text-archive:$id"
    private fun contactKey(peer:String)=digest(peer.toByteArray())
    private fun folder(path:String):String {
        require(path.startsWith("app:/submarine-") && validId(path.removePrefix("app:/submarine-")))
        return "$path-history"
    }

    suspend fun backup() {
        val state=repo.state.value
        if(!state.backupTextHistory || state.diskPath.isEmpty()) return
        val self=repo.identity.id
        val peers=state.peers.associateBy { it.id }
        val pending=state.events.asSequence().filter { event ->
            event.chatId in peers && event.isTextHistoryEvent() && archived(event.id) !in receipts &&
                (event.origin==event.chatId || event.origin==self && event.id in state.delivered)
        }.take(BATCH_SIZE*4).groupBy { it.chatId }
        val media=if(!state.backupSentAttachments) null else {
            var candidate:Event?=null
            for(event in state.events) {
                val file=event.attachment ?: continue
                if(event.kind!=Kind.GROUP && event.chatId in peers && event.origin==self && event.id in state.delivered &&
                    archived(event.id) !in receipts && repo.hasIntactVaultAttachment(self,file)) {
                    candidate=event
                    break
                }
            }
            candidate
        }
        if(pending.isEmpty() && media==null) return
        val root=folder(state.diskPath)
        api.mkdir(root)
        for((peer,events) in pending.entries.take(4)) for(batch in events.chunked(BATCH_SIZE)) {
            val entries=batch.map { TextHistoryEntry(it,state.localTimelineTimes[it.id] ?: it.timestamp) }
            val plain=codec.encodeToString(entries).toByteArray()
            require(plain.size<MAX_BATCH_BYTES-4096)
            val name="${contactKey(peer)}-${digest(plain)}.bin"
            api.upload("$root/$name",repo.cloudCrypto.encryptHistory(name,plain,peers.getValue(peer)))
            receipts.recordAll(batch.map { archived(it.id) })
        }
        if(media!=null) {
            val bytes=repo.attachmentBytes(self,requireNotNull(media.attachment))
            val entry=TextHistoryEntry(media,state.localTimelineTimes[media.id] ?: media.timestamp)
            val metadata=codec.encodeToString(entry).toByteArray()
            require(metadata.size<=MAX_MEDIA_METADATA)
            val plain=ByteBuffer.allocate(Int.SIZE_BYTES+metadata.size+bytes.size).putInt(metadata.size).put(metadata).put(bytes).array()
            val name="${contactKey(media.chatId)}-${digest(plain)}.media"
            api.upload("$root/$name",repo.cloudCrypto.encryptHistory(name,plain,peers.getValue(media.chatId)))
            receipts.record(archived(media.id))
        }
    }

    suspend fun inventory(path:String,contacts:Set<String>):Map<String,String> {
        val peers=contacts.associateBy(::contactKey)
        val result=linkedMapOf<String,String>()
        var offset=0
        do {
            val items=try {
                api.api("GET","/resources",mapOf("path" to folder(path),"limit" to "200","offset" to "$offset",
                    "sort" to "name","fields" to "_embedded.items.name,_embedded.items.type,_embedded.items.size"))
                    .getJSONObject("_embedded").getJSONArray("items")
            } catch(e:DiskHttpException) {
                if(e.status==404 && offset==0) return emptyMap()
                throw e
            }
            for(i in 0 until items.length()) {
                val item=items.getJSONObject(i)
                val name=item.optString("name")
                if(!batchFile.matches(name) || item.optString("type")!="file") continue
                val peer=peers[name.substringBefore('-')] ?: continue
                val limit=if(name.endsWith(".media")) MAX_MEDIA_BYTES else MAX_BATCH_BYTES
                if(item.optLong("size") in 1..limit.toLong()) result[name]=peer
            }
            offset+=items.length()
        } while(items.length()==200)
        return result
    }

    suspend fun restore(path:String,peer:String,name:String,cutoff:Long):Int {
        require(batchFile.matches(name) && name.startsWith(contactKey(peer)))
        val media=name.endsWith(".media")
        val limit=if(media) MAX_MEDIA_BYTES else MAX_BATCH_BYTES
        val plain=repo.cloudCrypto.decryptHistory(name,api.downloadHistory("${folder(path)}/$name",limit))
        require(name.substringBeforeLast('.')=="${contactKey(peer)}-${digest(plain)}")
        if(media) {
            val frame=ByteBuffer.wrap(plain)
            val length=frame.int
            require(length in 1..MAX_MEDIA_METADATA && frame.remaining()-length in 1..MAX_ATTACHMENT)
            val entry=codec.decodeFromString<TextHistoryEntry>(ByteArray(length).also { frame.get(it) }.decodeToString())
            if(entry.time !in 1..cutoff) return 0
            return repo.restoreDiskHistoryBatch(peer,listOf(entry),ByteArray(frame.remaining()).also { frame.get(it) }).also {
                receipts.record(archived(entry.event.id))
            }
        }
        val entries=codec.decodeFromString<List<TextHistoryEntry>>(plain.decodeToString())
        require(entries.size in 1..BATCH_SIZE)
        val historical=entries.filter { it.time in 1..cutoff }
        return repo.restoreDiskHistoryBatch(peer,historical).also {
            receipts.recordAll(historical.map { archived(it.event.id) })
        }
    }

    suspend fun delete(path:String)=api.remove(folder(path))
}
