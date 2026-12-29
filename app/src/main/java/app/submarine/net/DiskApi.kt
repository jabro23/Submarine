package app.submarine.net
import kotlinx.coroutines.ensureActive

import android.util.Base64
import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URL
import java.net.URLEncoder
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HttpsURLConnection

class DiskHttpException(val status: Int,message: String): IllegalStateException(message)
internal class IncompleteDiskPacket:IllegalStateException("Диск: пакет ещё загружается")
internal const val ATTACHMENT_BYTES_SENT=1f

// Disk sorts directories and files separately, with directories first.
internal fun diskScanFinished(type:String,modified:Long,cutoff:Long) =
    type=="file" && modified<cutoff

internal fun diskRetryDelayMillis(header: String?, nowMillis: Long): Long {
    val value = header?.trim().orEmpty()
    value.toLongOrNull()?.let { seconds -> return seconds.coerceIn(1, 3600) * 1000 }
    val date = runCatching { ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() }.getOrNull()
    return date?.let { (it.toEpochMilli() - nowMillis).coerceIn(1000, 3_600_000) } ?: 30_000
}

internal fun completeSmallPacket(names:Set<String>):ByteArray? {
    val commits=names.filter { it.startsWith("done_") }
    for(commit in commits) {
        val fields=commit.split('_')
        if(fields.size!=3 || fields[2].length!=64) continue
        val count=fields[1].toIntOrNull()?.takeIf { it in 1..100 } ?: continue
        val version="g"+fields[2].take(12)+"_"
        val encoded=StringBuilder()
        for(index in 0 until count) {
            val part="p"+index.toString().padStart(3,'0')+"_"
            val block=names.firstOrNull { it.startsWith(version+part) }?.removePrefix(version+part)
                ?: names.firstOrNull { it.startsWith(part) }?.removePrefix(part)
            if(block==null || block.length>220) break
            encoded.append(block)
            if(index==count-1) {
                val bytes=runCatching { java.util.Base64.getUrlDecoder().decode(encoded.toString()) }.getOrNull()
                if(bytes!=null && bytes.size<=16384 && digest(bytes)==fields[2]) return bytes
            }
        }
    }
    return null
}

internal interface DiskMailbox {
    suspend fun mkdir(path: String)
    suspend fun uploadSmall(path: String, bytes: ByteArray)
    suspend fun upload(path: String, bytes: ByteArray)
    suspend fun upload(path:String,bytes:ByteArray,onProgress:(Float)->Unit) = upload(path,bytes)
    suspend fun list(publicUrl: String, path: String, onFile: (String, String) -> Unit = { _, _ -> }): List<String>
    suspend fun listRecentCalls(publicUrl:String,path:String,cutoff:Long,onFile:(String,String)->Unit) =
        list(publicUrl,path) { name,modified -> if(name.startsWith("call-")) onFile(name,modified) }
    suspend fun listRecentMessages(publicUrl:String,path:String,cutoff:Long,onFile:(String,String)->Unit) = list(publicUrl,path,onFile)
    suspend fun listRecentGroupPosts(publicUrl:String,path:String,cutoff:Long,onFile:(String,String)->Unit) =
        list(publicUrl,path,onFile)
    suspend fun download(publicUrl: String, path: String, maxBytes: Int = app.submarine.core.MAX_ENVELOPE): ByteArray
}

internal class DiskApi(private val account: YandexAccount) : DiskMailbox {
    private val partRequests = Semaphore(4)
    private val requests = Semaphore(6)
    private val rateLimitedUntil = AtomicLong()
    private val weatherRequests=Mutex()
    private val base = "https://cloud-api.yandex.net/v1/disk"
    private fun query(params: Map<String,String>) = params.entries.joinToString("&") { URLEncoder.encode(it.key,"UTF-8")+"="+URLEncoder.encode(it.value,"UTF-8") }
    suspend fun api(method: String,endpoint: String,params: Map<String,String>,authorized: Boolean = true,allowConflict: Boolean = false,body: JSONObject? = null): JSONObject = request(method,endpoint,params,authorized,allowConflict,body)

    private suspend fun request(method:String,endpoint:String,params:Map<String,String>,authorized:Boolean=true,
        allowConflict:Boolean=false,body:JSONObject?=null,mayStart:()->Boolean={ true }):JSONObject {
        checkRateLimit()
        val token = if(authorized) account.accessToken() else null
        return requests.withPermit { withContext(Dispatchers.IO) {
            checkRateLimit()
            if(!mayStart()) throw UploadWithdrawn()
            val connection = URL("$base$endpoint?${query(params)}").openConnection() as HttpsURLConnection
            try {
                connection.requestMethod = method; connection.connectTimeout = 10000; connection.readTimeout = 10000; connection.instanceFollowRedirects = false; connection.useCaches = false; connection.setRequestProperty("Cache-Control","no-cache")
                if(token != null) connection.setRequestProperty("Authorization","OAuth $token")
                if(body != null) { val bytes = body.toString().toByteArray(); connection.doOutput = true; connection.setRequestProperty("Content-Type","application/json"); connection.setFixedLengthStreamingMode(bytes.size); connection.outputStream.use { it.write(bytes) } }
                val code = connection.responseCode
                if (code == 429) {
                    val retryAt = SystemClock.elapsedRealtime() + diskRetryDelayMillis(connection.getHeaderField("Retry-After"), System.currentTimeMillis())
                    rateLimitedUntil.accumulateAndGet(retryAt, ::maxOf)
                    throw rateLimitError()
                }
                if(code==401 && token!=null) account.rejectToken(token)
                if(allowConflict && code == 409) return@withContext JSONObject()
                if(code !in 200..299) throw DiskHttpException(code, when(code) { 401 -> "Диск: войдите в аккаунт заново"; 403 -> "Диск: недостаточно прав для этой операции"; else -> "Диск: HTTP $code" })
                connection.inputStream.use { input -> val bytes = bounded(input,1_048_576); if(bytes.isEmpty()) JSONObject() else JSONObject(bytes.toString(Charsets.UTF_8)) }
            } finally { connection.disconnect() }
        } }
    }

    internal fun rateLimitRemainingMillis(): Long =
        (rateLimitedUntil.get() - SystemClock.elapsedRealtime()).coerceAtLeast(0)

    suspend fun quota():DiskQuota {
        val data=api("GET","",mapOf("fields" to "total_space,used_space"))
        val total=data.getLong("total_space")
        val used=data.getLong("used_space")
        require(total>0 && used>=0)
        return DiskQuota(total,used)
    }

    internal suspend fun appUsage():DiskAppUsage = countDiskAppUsage { path,offset ->
        val embedded=try {
            api("GET","/resources",mapOf(
                "path" to path,"limit" to "200","offset" to offset.toString(),"sort" to "name",
                "fields" to "_embedded.total,_embedded.items.name,_embedded.items.type,_embedded.items.size"
            )).getJSONObject("_embedded")
        } catch(e:DiskHttpException) {
            if(e.status==404 && path!="app:/") return@countDiskAppUsage DiskUsagePage(emptyList(),0)
            throw e
        }
        val items=embedded.getJSONArray("items")
        DiskUsagePage(List(items.length()) { index ->
            val item=items.getJSONObject(index)
            DiskUsageEntry(item.getString("name"),item.getString("type")=="dir",
                item.optLong("size",-1).takeIf { it>=0 })
        },embedded.getInt("total"))
    }

    internal suspend fun macroFields(file:String,fields:Set<String>):app.submarine.core.MacroFields {
        app.submarine.core.macroRequire(app.submarine.core.validMacroFilename(file),app.submarine.core.MacroProblem.SOURCE_FILE)
        val href=macroDiskRequest("link") {
            if(!account.isSignedIn()) throw app.submarine.core.MacroFailure(app.submarine.core.MacroProblem.AUTHORIZATION,"link")
            loadAqwaDownloadLink(file) { path ->
                try {
                    api("GET","/resources/download",mapOf("path" to path)).getString("href").also {
                        android.util.Log.d("SubmarineAqwa","Link $path: HTTP 2xx")
                    }
                } catch(e:DiskHttpException) {
                    android.util.Log.d("SubmarineAqwa","Link $path: HTTP ${e.status}")
                    throw e
                }
            }
        }
        val bytes=macroDiskRequest("download") { transfer(href,null,128*1024) }
        val result=app.submarine.core.parseMacroFields(bytes,fields)
        android.util.Log.d("SubmarineAqwa","Download $file: HTTP 2xx, ${result.values.size} fields, ${result.errors.size} invalid or missing")
        return result
    }

    internal suspend fun weatherBackup(file:String,force:Boolean,maxAgeSeconds:Int):ByteArray = weatherRequests.withLock {
        require(file=="cities.json" || file.matches(Regex("[1-9][0-9]{0,17}\\.json")))
        val folder="app:/submarine-weather"
        suspend fun read():ByteArray? = try { downloadHistory("$folder/$file",256*1024) }
            catch(e:DiskHttpException) { if(e.status==404) null else throw e }
        fun stamp(bytes:ByteArray?)=if(bytes==null) 0L else runCatching { JSONObject(bytes.decodeToString()).optLong("updatedAt") }.getOrDefault(0L)
        val previous=read()
        val oldStamp=stamp(previous)
        val age=System.currentTimeMillis()/1000-oldStamp
        val freshFor=if(file=="cities.json") 21_600 else if(force) 30 else maxAgeSeconds
        if(previous!=null && age in 0 until freshFor) return@withLock previous
        try {
            mkdir("$folder/requests/${file.removeSuffix(".json")}-${System.currentTimeMillis()}.req")
            repeat(10) {
                delay(4_000)
                val latest=read()
                if(latest!=null && stamp(latest)>oldStamp) return@withLock latest
            }
        } catch(e:kotlinx.coroutines.CancellationException) { throw e }
        catch(e:Exception) { if(previous==null) throw e }
        previous ?: throw java.io.IOException("Weather backup is pending")
    }

    private fun checkRateLimit() {
        if (rateLimitRemainingMillis() > 0) throw rateLimitError()
    }

    private fun rateLimitError() = DiskHttpException(429, "Диск: слишком много запросов, повторим позже")
    override suspend fun mkdir(path: String) {
        require(path.startsWith("app:/submarine-"))
        // Existing parent folders can report 423 while a descendant operation is running.
        try {
            val existing = api("GET","/resources",mapOf("path" to path,"fields" to "type"))
            check(existing.optString("type") == "dir") { "Disk path is not a directory" }
            return
        } catch(e: IllegalStateException) { if(e !is DiskHttpException || e.status != 404) throw e }
        api("PUT","/resources",mapOf("path" to path),allowConflict = true)
    }
    suspend fun publish(path: String, file:Boolean=false): String {
        require(path.startsWith("app:/submarine-"))
        api("PUT","/resources/publish",mapOf("path" to path))
        return api("GET","/resources",mapOf("path" to path,"fields" to "public_url")).getString("public_url").also { require(if(file) validPublicFileUrl(it) else validPublicDiskUrl(it)) }
    }
    suspend fun publicMetadata(url: String,path: String,offset: Int = 0) = api("GET","/public/resources",mapOf("public_key" to url,"path" to path,"limit" to "100","offset" to "$offset","sort" to "-modified"),false)
    // Small encrypted control packets use directory names: no download-host dependency.
    // Names contain only HPKE ciphertext, never plaintext, tokens, or keys.
    override suspend fun uploadSmall(path:String,bytes:ByteArray) = uploadSmallChecked(path,bytes) { true }

    internal suspend fun uploadSmallIf(path:String,bytes:ByteArray,allowed:()->Boolean):Boolean {
        if(!allowed()) return false
        return try { uploadSmallChecked(path,bytes,allowed); true }
        catch(_:UploadWithdrawn) { false }
    }

    private suspend fun uploadSmallChecked(path:String,bytes:ByteArray,allowed:()->Boolean) {
        require(bytes.size <= 16_384)
        val encoded = android.util.Base64.encodeToString(bytes,android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)
        val root = path.removeSuffix(".bin")+".meta"
        // A packet is immutable. Retry completes missing parts; it never deletes an active subtree.
        val existing = try {
            request("PUT","/resources",mapOf("path" to root),mayStart=allowed)
            emptySet()
        } catch(e:DiskHttpException) {
            if(e.status!=409) throw e
            val names=hashSetOf<String>()
            var offset=0
            while(true) {
                val items=request("GET","/resources",mapOf("path" to root,"limit" to "200","offset" to offset.toString(),
                    "fields" to "_embedded.items.name"),mayStart=allowed).getJSONObject("_embedded").getJSONArray("items")
                for(i in 0 until items.length()) names.add(items.getJSONObject(i).getString("name"))
                if(items.length()<200) break
                offset+=items.length()
                check(offset<=100_000) { "Too many packet parts" }
            }
            names
        }
        if(completeSmallPacket(existing)!=null) return
        val parts = encoded.chunked(220)
        // Legacy interrupted attempts can contain different ciphertext: finish without deleting them.
        val generation = digest(bytes).take(12)
        val expected = parts.mapIndexed { index,part -> "g${generation}_p${index.toString().padStart(3,'0')}_$part" }
        for(batch in expected.filterNot(existing::contains).chunked(4)) coroutineScope {
            batch.map { name -> async { partRequests.withPermit {
                request("PUT","/resources",mapOf("path" to "$root/$name"),allowConflict=true,mayStart=allowed)
            } } }.awaitAll()
        }
        request("PUT","/resources",mapOf("path" to "$root/done_${parts.size}_${digest(bytes)}"),allowConflict=true,mayStart=allowed)
    }
    suspend fun downloadSmall(url: String,path: String): ByteArray {
        val names = mutableSetOf<String>()
        var offset = 0
        while(true) {
            val items = publicMetadata(url,path,offset).getJSONObject("_embedded").getJSONArray("items")
            for(i in 0 until items.length()) names.add(items.getJSONObject(i).getString("name"))
            completeSmallPacket(names)?.let { return it }
            if(items.length()<100) break
            offset+=items.length()
        }
        throw IncompleteDiskPacket()
    }

    override suspend fun upload(path: String,bytes: ByteArray) = upload(path,bytes) {}

    override suspend fun upload(path:String,bytes:ByteArray,onProgress:(Float)->Unit) {
        uploadChecked(path,bytes,onProgress,allowed={true})
    }

    internal suspend fun uploadIf(path:String,bytes:ByteArray,onProgress:((Float)->Unit)?=null,fastSmall:Boolean=false,allowed:()->Boolean):Boolean {
        if(!allowed()) return false
        return try { uploadChecked(path,bytes,onProgress,allowed,fastSmall); true }
        catch(_:UploadWithdrawn) { false }
    }

    private class UploadWithdrawn:IllegalStateException()

    private suspend fun uploadChecked(path:String,bytes:ByteArray,onProgress:((Float)->Unit)?,allowed:()->Boolean,fastSmall:Boolean=false) {
        require(path.startsWith("app:/submarine-") && bytes.size <= app.submarine.core.MAX_ENVELOPE)
        val href = request("GET","/resources/upload",mapOf("path" to path,"overwrite" to "true"),mayStart=allowed).getString("href")
        try { transfer(href,bytes,onProgress=onProgress,mayUpload=allowed,fastSmall=fastSmall) }
        catch(timeout:java.net.SocketTimeoutException) {
            // The final response can time out after Disk has already committed the upload.
            val remote=try { api("GET","/resources",mapOf("path" to path,"fields" to "sha256,size")) }
                catch(e:kotlinx.coroutines.CancellationException){throw e} catch(_:Exception){throw timeout}
            if(remote.optLong("size")!=bytes.size.toLong() || remote.optString("sha256")!=digest(bytes)) throw timeout
        }
    }
    suspend fun shareLarge(resolver:android.content.ContentResolver,uri:android.net.Uri,
        prepare:(String)->Unit,beforePublish:suspend ()->Unit,progress:(Long,Long)->Unit):Pair<String,String> = withContext(Dispatchers.IO) {
        var name="Файл"; var size=-1L
        resolver.query(uri,arrayOf(android.provider.OpenableColumns.DISPLAY_NAME,android.provider.OpenableColumns.SIZE),null,null,null)?.use {
            if(it.moveToFirst()) { name=it.getString(0)?.take(120)?:"Файл"; if(!it.isNull(1)) size=it.getLong(1) }
        }
        val path="app:/submarine-share-"+java.util.UUID.randomUUID()+"-"+name.replace(Regex("""[^\p{L}\p{N}._-]"""),"_")
        prepare(path.removePrefix("app:/"))
        val url=URL(api("GET","/resources/upload",mapOf("path" to path,"overwrite" to "false")).getString("href"))
        require(url.protocol=="https" && url.userInfo==null && url.port in listOf(-1,443) && listOf("yandex.net","yandex.ru","yandex.com","yandexcloud.net").any { url.host==it || url.host.endsWith("."+it) })
        val conn=url.openConnection() as HttpsURLConnection
        try {
            conn.instanceFollowRedirects=false; conn.connectTimeout=15000; conn.readTimeout=60000
            conn.requestMethod="PUT"; conn.doOutput=true
            if(size>=0) conn.setFixedLengthStreamingMode(size) else conn.setChunkedStreamingMode(65536)
            var sent=0L; var last=0L; progress(0,size)
            checkNotNull(resolver.openInputStream(uri)).use { input -> conn.outputStream.use { out ->
                val buffer=ByteArray(65536)
                while(true) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    val n=input.read(buffer); if(n<0) break
                    out.write(buffer,0,n); sent+=n
                    val now=android.os.SystemClock.elapsedRealtime()
                    if(now-last>=200) { progress(sent,size); last=now }
                }
            } }
            check(conn.responseCode in 200..299) { "Диск не принял файл: HTTP "+conn.responseCode }
            progress(sent,size)
            beforePublish()
            name to publish(path,file=true)
        } finally { conn.disconnect() }
    }

    suspend fun remove(path: String) = deleteResource(path,true)

    suspend fun removeSharedFile(name:String) {
        require(sharedName.matches(name))
        deleteResource("app:/$name",false)
    }

    private suspend fun deleteResource(path: String,permanent:Boolean) {
        require(path.startsWith("app:/submarine-"))
        try {
            val result = api("DELETE","/resources",mapOf("path" to path,"permanently" to permanent.toString()))
            val href = result.optString("href")
            if(href.isNotEmpty()) {
                val url = URL(href)
                check(url.protocol == "https" && url.host == "cloud-api.yandex.net" && url.path.startsWith("/v1/disk/operations/"))
                repeat(30) {
                    val state = api("GET",url.path.removePrefix("/v1/disk"),emptyMap()).optString("status")
                    if(state == "success") return
                    check(state != "failed") { "Диск: удаление не завершено" }
                    kotlinx.coroutines.delay(1000)
                }
                error("Диск: удаление ещё выполняется. Проверьте папку позже.")
            }
        } catch(e: IllegalStateException) { if(e !is DiskHttpException || e.status != 404) throw e }
    }

    override suspend fun list(publicUrl:String,path:String,onFile:(String,String)->Unit):List<String> =
        listFiles(publicUrl,path,null,null,onFile)

    override suspend fun listRecentCalls(publicUrl:String,path:String,cutoff:Long,onFile:(String,String)->Unit):List<String> =
        listFiles(publicUrl,path,cutoff,"call-",onFile)

    override suspend fun listRecentMessages(publicUrl:String,path:String,cutoff:Long,onFile:(String,String)->Unit):List<String> =
        listFiles(publicUrl,path,cutoff,null,onFile)

    override suspend fun listRecentGroupPosts(publicUrl:String,path:String,cutoff:Long,onFile:(String,String)->Unit):List<String> =
        listFiles(publicUrl,path,cutoff,null,onFile,maxEntries=Int.MAX_VALUE)

    private suspend fun listFiles(publicUrl:String,path:String,cutoff:Long?,prefix:String?,onFile:(String,String)->Unit,maxEntries:Int=10_000):List<String> {
        require(validPublicDiskUrl(publicUrl))
        val result = mutableListOf<String>(); var offset = 0
        while(offset < maxEntries) {
            // Keep the first incremental poll small. Fetch long directory runs in bulk.
            val pageSize=minOf(maxEntries-offset,if(offset==0 && cutoff!=null) 100 else 1000)
            val response = api("GET","/public/resources",mapOf("public_key" to publicUrl,"path" to path,"limit" to pageSize.toString(),"offset" to "$offset","sort" to "-modified",
                "fields" to "_embedded.items.name,_embedded.items.modified,_embedded.items.type,_embedded.items.size,_embedded.items.md5,_embedded.total"),false)
            val page=response.getJSONObject("_embedded")
            val items=page.getJSONArray("items")
            for(i in 0 until items.length()) {
                val item = items.getJSONObject(i); val name = item.optString("name")
                val modified=item.optString("modified")
                if(cutoff!=null) {
                    val time=runCatching { java.time.OffsetDateTime.parse(modified).toInstant().toEpochMilli() }.getOrNull()
                    if(time!=null && time<cutoff) {
                        if(diskScanFinished(item.optString("type"),time,cutoff)) return result
                        continue
                    }
                }
                if(prefix!=null && !name.startsWith(prefix)) continue
                val controlFile=isDiskControlFile(name)
                if((item.optString("type") == "file" || (item.optString("type") == "dir" && name.endsWith(".meta"))) && (controlFile || name.matches(Regex("(?:ack-|call-[012]-|call-|capabilities-)?[a-f0-9-]{36}\\.(bin|meta)"))) && item.optLong("size") <= app.submarine.core.MAX_ENVELOPE) {
                    result.add(name)
                    val checksum=if(controlFile) item.optString("md5") else ""
                    onFile(name,if(checksum.isEmpty()) modified else "$modified/$checksum")
                }
            }
            if(items.length()==0) break
            if(page.has("total")) {
                if(offset+items.length()>=page.optLong("total",Long.MAX_VALUE)) break
            } else if(items.length()<pageSize) break
            offset += items.length()
        }
        return result
    }
    override suspend fun download(publicUrl: String,path: String,maxBytes:Int): ByteArray {
        require(validPublicDiskUrl(publicUrl))
        if(path.endsWith(".meta")) return downloadSmall(publicUrl,path)
        val href = api("GET","/public/resources/download",mapOf("public_key" to publicUrl,"path" to path),false).getString("href")
        return transfer(href,null,maxBytes)
    }

    internal suspend fun downloadHistory(path:String,maxBytes:Int):ByteArray {
        val href=api("GET","/resources/download",mapOf("path" to path)).getString("href")
        return transfer(href,null,maxBytes)
    }
    private suspend fun transfer(href: String,bytes: ByteArray?,downloadLimit:Int=app.submarine.core.MAX_ENVELOPE,
        onProgress:((Float)->Unit)?=null,mayUpload:()->Boolean={ true },fastSmall:Boolean=false): ByteArray = requests.withPermit { withContext(Dispatchers.IO) {
        checkRateLimit()
        var address = href
        repeat(4) {
            val url = URL(address)
            require(url.protocol == "https" && url.userInfo == null && (url.port == -1 || url.port == 443) && listOf("yandex.net","yandex.ru","yandex.com","yandexcloud.net").any { url.host == it || url.host.endsWith(".$it") }) { "Диск вернул неподдерживаемый адрес загрузки" }
            val connection = url.openConnection() as HttpsURLConnection
            try {
                connection.connectTimeout = if(fastSmall) 4000 else 10000; connection.readTimeout = if(fastSmall) 8000 else if(bytes != null && bytes.size >= 1024*1024) 120000 else 30000; connection.instanceFollowRedirects = false; connection.useCaches = false; connection.setRequestProperty("Cache-Control","no-cache")
                if(bytes != null) {
                    connection.requestMethod="PUT"
                    connection.doOutput=true
                    connection.setFixedLengthStreamingMode(bytes.size)
                    if(!mayUpload()) throw UploadWithdrawn()
                    connection.outputStream.use { stream ->
                        var sent=0
                        var reportedAt=0L
                        while(sent<bytes.size) {
                            coroutineContext.ensureActive()
                            if(!mayUpload()) throw UploadWithdrawn()
                            val count=minOf(65_536,bytes.size-sent)
                            stream.write(bytes,sent,count)
                            sent+=count
                            val now=SystemClock.elapsedRealtime()
                            if(sent==bytes.size || now-reportedAt>=150L) {
                                onProgress?.invoke(if(sent==bytes.size) ATTACHMENT_BYTES_SENT
                                    else (sent.toFloat()/bytes.size).coerceAtMost(.99f))
                                reportedAt=now
                            }
                        }
                    }
                    coroutineContext.ensureActive()
                }
                val code = connection.responseCode
                if(bytes == null && code in listOf(301,302,303,307,308)) { address = URL(url,connection.getHeaderField("Location") ?: error("Нет адреса загрузки")).toString() }
                else {
                    if(code !in 200..299) throw DiskHttpException(code,"Не удалось передать файл: HTTP $code")
                    return@withContext connection.inputStream.use { bounded(it,if(bytes == null) downloadLimit else 65536) }
                }
            } finally { connection.disconnect() }
        }
        error("Слишком много перенаправлений Диска")
    } }
    private fun bounded(input: java.io.InputStream,limit: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream(); val buffer = ByteArray(16384)
        while(true) { val n = input.read(buffer); if(n < 0) break; check(output.size()+n <= limit) { "Слишком большой ответ Диска" }; output.write(buffer,0,n) }
        return output.toByteArray()
    }
}
fun validPublicDiskUrl(value: String): Boolean = runCatching {
    val url = URL(value)
    url.protocol == "https" && url.userInfo == null && url.port == -1 && url.host in setOf("disk.yandex.ru","disk.yandex.com","disk.yandex.com.tr","yadi.sk") && url.path.startsWith("/d/") && value.length <= 2048
}.getOrDefault(false)



fun validPublicFileUrl(value:String):Boolean = validPublicDiskUrl(value) || runCatching {
    val url=URL(value)
    url.path.startsWith("/i/") && validPublicDiskUrl(value.replaceFirst("/i/","/d/"))
}.getOrDefault(false)
