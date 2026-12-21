package app.submarine.net

import app.submarine.core.Event
import app.submarine.core.Kind
import app.submarine.core.validId

private const val MIB=1024L*1024
private const val MIN_FREE_BYTES=64*MIB
internal const val AGE_OF_COPY_MS=30L*24*60*60*1000

enum class DiskQuotaLevel { NORMAL, LOW, CRITICAL, FULL }

data class DiskQuota(val total:Long,val used:Long) {
    val free get()=(total-used).coerceAtLeast(0)
    val fraction get()=if(total>0) (used.toDouble()/total).coerceIn(0.0,1.0).toFloat() else 0f
    val level get()=when {
        free==0L -> DiskQuotaLevel.FULL
        fraction>=.98f || free<MIN_FREE_BYTES -> DiskQuotaLevel.CRITICAL
        fraction>=.90f -> DiskQuotaLevel.LOW
        else -> DiskQuotaLevel.NORMAL
    }
}

data class DiskQuotaStatus(
    val quota:DiskQuota?=null,
    val loading:Boolean=false,
    val error:Boolean=false,
    val needsQuotaPermission:Boolean=false,
    val knownFull:Boolean=false,
    val cleanupChecked:Boolean=false,
    val removed:Int=0,
    val cleanupFailed:Boolean=false
) {
    val level get()=if(knownFull) DiskQuotaLevel.FULL else quota?.level
}

internal data class DiskAppUsage(val bytes:Long,val partial:Boolean)
internal data class DiskUsageEntry(val name:String,val directory:Boolean,val size:Long?)
internal data class DiskUsagePage(val entries:List<DiskUsageEntry>,val total:Int)

private val mailboxFolder=Regex("c-[a-f0-9]{32}")
private val metadataFolder=Regex("(?:ack-|call-[012]-|call-)?[a-f0-9-]{36}\\.meta")

internal suspend fun countDiskAppUsage(
    maxPages:Int=64,
    readPage:suspend (path:String, offset:Int)->DiskUsagePage
):DiskAppUsage {
    val root="app:/"
    val folders=ArrayDeque(listOf(root))
    val visited=hashSetOf<String>()
    var bytes=0L
    var partial=false
    var pages=0
    while(folders.isNotEmpty()) {
        val folder=folders.removeFirst()
        var offset=0
        do {
            if(pages++>=maxPages) return DiskAppUsage(bytes,partial=true)
            val page=readPage(folder,offset)
            if(page.entries.isEmpty() && offset<page.total) partial=true
            for(entry in page.entries) {
                val name=entry.name
                if(name.isEmpty() || name=="." || name==".." || '/' in name || '\\' in name) continue
                if(folder==root) {
                    if(entry.directory) {
                        if(!name.startsWith("submarine-") || !validId(name.removePrefix("submarine-").removeSuffix("-history").removeSuffix("-attachments-v1"))) continue
                    } else {
                        val suffix=name.removePrefix("submarine-share-")
                        if(suffix==name || suffix.getOrNull(36)!='-' || !validId(suffix.take(36))) continue
                    }
                }
                val path=folder.trimEnd('/')+"/"+name
                if(!visited.add(path)) continue
                if(entry.directory) {
                    // Control packets stored as directory names contain no file payload.
                    if(!mailboxFolder.matches(folder.substringAfterLast('/')) || !metadataFolder.matches(name)) folders.addLast(path)
                } else if(entry.size!=null && entry.size>=0) {
                    bytes+=entry.size.coerceAtMost(Long.MAX_VALUE-bytes)
                } else partial=true
            }
            offset+=page.entries.size
        } while(page.entries.isNotEmpty() && offset<page.total)
    }
    return DiskAppUsage(bytes,partial)
}

internal fun eligibleDiskAttachmentCopy(
    event:Event,owner:String,delivered:Collection<String>,outbox:Collection<String>,now:Long
):Boolean = event.kind==Kind.MESSAGE && event.origin==owner && event.attachment!=null &&
    event.attachment.mime!=LINK_PREVIEW_MIME && event.text.isBlank() && event.quote.isBlank() && event.replyTo==null &&
    event.timestamp in 1..(now-AGE_OF_COPY_MS) && validId(event.id) &&
    event.id in delivered && event.id !in outbox
