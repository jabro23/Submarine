package app.submarine.data

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.LruCache
import android.util.AtomicFile
import app.submarine.core.Attachment
import app.submarine.core.MAX_ATTACHMENT
import app.submarine.net.digest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer

internal val attachmentCacheRetentionOptions = listOf(1,24,168,720,0)
internal const val CIRCLE_PREVIEW_FPS=24
internal const val CIRCLE_PREVIEW_MAX_SECONDS=10
internal const val CIRCLE_PREVIEW_FRAME_SIZE=128
private const val CIRCLE_PREVIEW_MAX_FRAMES=CIRCLE_PREVIEW_FPS*CIRCLE_PREVIEW_MAX_SECONDS
private const val CIRCLE_PREVIEW_MAX_BYTES=5*1024*1024
private const val ORIGINAL_CACHE_LIMIT = 128L * 1024 * 1024
private const val ORIGINAL_CACHE_FILES = 1024
private const val MILLIS_PER_HOUR = 60 * 60 * 1000L

/** Disposable copies and previews. Original attachments remain in the encrypted message vault. */
class AttachmentCache(context: Context) {
    private val contextResources=context.resources
    private val playedGifs=context.getSharedPreferences("gif-first-play",Context.MODE_PRIVATE)
    fun hasPlayedGif(key:String)=playedGifs.contains(key)
    @Synchronized fun claimGifPlayback(key:String):Boolean {
        if(hasPlayedGif(key)) return false
        playedGifs.edit().putBoolean(key,true).apply()
        return true
    }
    private val root = File(context.cacheDir,"attachment-previews").apply { mkdirs() }
    private val disk = File(root,"vault")
    private val files = EncryptedFiles(object : ContextWrapper(context) { override fun getFilesDir() = root })
    private val mutex = Mutex()
    private val originals = File(root,"originals")
    private val originalsLock = Mutex()

    internal suspend fun original(
        author: String, file: Attachment, retentionHours: ()->Int, cacheEnabled: ()->Boolean, decrypt: ()->ByteArray
    ): ByteArray = originalsLock.withLock {
        if(!cacheEnabled()) return@withLock decrypt()
        val name = digest("$author:${file.id}:${file.sha256}".toByteArray()) + ".bin"
        val copy = File(originals,name)
        val storage = AtomicFile(copy)
        val now = System.currentTimeMillis()
        val hours = retentionHours()
        val cached = if(copy.isFile && !expired(copy,hours,now)) runCatching {
            storage.openRead().use {
                if(file.size !in 1..MAX_ATTACHMENT || it.channel.size()!=file.size.toLong()) null
                else ByteArray(file.size).also { bytes -> java.io.DataInputStream(it).readFully(bytes) }
                    .takeIf { bytes -> digest(bytes)==file.sha256 }
            }
        }.getOrNull() else null
        if(cached!=null) return@withLock cached
        storage.delete()
        val bytes = decrypt()
        if(cacheEnabled()) runCatching {
            originals.mkdirs()
            val output = storage.startWrite()
            try {
                output.write(bytes)
                storage.finishWrite(output)
            } catch(e: Exception) {
                storage.failWrite(output)
                throw e
            }
            trimOriginals()
        }
        bytes
    }

    private fun trimOriginals() {
        val entries=originals.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".bin") }
        var size=entries.sumOf { it.length() }
        var count=entries.size
        if(size<=ORIGINAL_CACHE_LIMIT && count<=ORIGINAL_CACHE_FILES) return
        for(entry in entries.sortedBy { it.lastModified() }) {
            if(size<=ORIGINAL_CACHE_LIMIT && count<=ORIGINAL_CACHE_FILES) break
            val length=entry.length()
            if(entry.delete()) {
                size-=length
                count--
            }
        }
    }

    private fun expired(file: File,hours: Int,now: Long): Boolean =
        hours>0 && file.lastModified()<=now-hours*MILLIS_PER_HOUR

    private fun clearOriginalsLocked() {
        originals.listFiles().orEmpty().filter { it.isFile }.forEach {
            check(it.delete() || !it.exists()) { "Не удалось удалить копию вложения" }
        }
    }

    internal suspend fun clearOriginals() = withContext(Dispatchers.IO) {
        originalsLock.withLock { clearOriginalsLocked() }
    }

    internal suspend fun prune(hours: Int, plaintextEnabled: Boolean) = withContext(Dispatchers.IO) {
        mutex.withLock {
            waveLock.withLock {
                val now=System.currentTimeMillis()
                if(hours>0) {
                    val files=disk.listFiles().orEmpty().filter {
                        it.isFile && !it.name.startsWith("file-gif-") && expired(it,hours,now)
                    }
                    if(files.isNotEmpty()) {
                        files.forEach { it.delete() }
                        waves.evictAll(); memory.evictAll(); animatedBytes.evictAll(); circleFrames.evictAll(); previewBytes=null
                    }
                }
                originalsLock.withLock {
                    if(!plaintextEnabled) clearOriginalsLocked()
                    else if(hours>0) originals.listFiles().orEmpty().filter { it.isFile && expired(it,hours,now) }
                        .forEach { it.delete() }
                }
            }
        }
    }
    private data class Entry(val state: Drawable.ConstantState,val bytes: Int)
    private val memory = object : LruCache<String,Entry>(32 * 1024 * 1024) {
        override fun sizeOf(key: String,value: Entry) = value.bytes
    }
    private val animatedBytes = object : LruCache<String,ByteArray>(12 * 1024 * 1024) {
        override fun sizeOf(key: String,value: ByteArray) = value.size
    }
    private val circleFrames = object : LruCache<String,List<Bitmap>>(8 * 1024 * 1024) {
        override fun sizeOf(key:String,value:List<Bitmap>)=value.sumOf { it.allocationByteCount }
    }
    private var circleCacheGeneration=0L
    internal fun peekCircleFrames(hash:String):List<Bitmap>?=circleFrames.get(hash)

    internal suspend fun loadCircleFrames(hash:String,onProgress:suspend (List<Bitmap>)->Unit={},
        onReady:suspend (List<Bitmap>)->Unit={},create:suspend ()->List<Bitmap>):List<Bitmap> {
        peekCircleFrames(hash)?.let { return it }
        val name="preview-circle-v4-$CIRCLE_PREVIEW_FPS-$hash"
        val stored=File(disk,"$name.enc")
        val (generation,encoded)=mutex.withLock {
            circleCacheGeneration to runCatching {
                if(files.exists(name)) files.read(name).takeIf { it.size<=CIRCLE_PREVIEW_MAX_BYTES } else null
            }.getOrNull()
        }
        val cached=try { encoded?.let { decodeCircleFrames(it,onProgress) } }
        catch(e:CancellationException) { throw e }
        catch(_:Exception) { null }
        val frames=cached ?: create()
        if(frames.isEmpty()) return frames
        mutex.withLock {
            if(generation==circleCacheGeneration) {
                circleFrames.put(hash,frames)
                if(cached!=null) stored.setLastModified(System.currentTimeMillis())
            }
        }
        onReady(frames)
        val payload=try { if(cached==null) encodeCircleFrames(frames) else null }
        catch(e:CancellationException) { throw e }
        catch(_:Exception) { null }
        if(payload!=null && payload.size<=CIRCLE_PREVIEW_MAX_BYTES) mutex.withLock {
            if(generation==circleCacheGeneration) {
                runCatching {
                    disk.mkdirs()
                    val previousSize=stored.length()
                    files.write(name,payload)
                    accountPreviewWrite(stored.length()-previousSize)
                }
            }
        }
        return frames
    }

    private suspend fun encodeCircleFrames(frames:List<Bitmap>):ByteArray = ByteArrayOutputStream().use { buffer ->
        require(frames.size in 1..CIRCLE_PREVIEW_MAX_FRAMES)
        DataOutputStream(buffer).use { output ->
            output.writeInt(frames.size)
            frames.forEach { bitmap ->
                currentCoroutineContext().ensureActive()
                val jpeg=ByteArrayOutputStream().use { bytes ->
                    check(bitmap.compress(Bitmap.CompressFormat.JPEG,72,bytes))
                    bytes.toByteArray()
                }
                output.writeInt(jpeg.size)
                output.write(jpeg)
            }
        }
        buffer.toByteArray()
    }

    private suspend fun decodeCircleFrames(bytes:ByteArray,onFrames:suspend (List<Bitmap>)->Unit):List<Bitmap> = DataInputStream(bytes.inputStream()).use { input ->
        val count=input.readInt()
        require(count in 1..CIRCLE_PREVIEW_MAX_FRAMES)
        val frames=ArrayList<Bitmap>(count)
        val options=BitmapFactory.Options().apply { inPreferredConfig=Bitmap.Config.RGB_565 }
        repeat(count) {
            currentCoroutineContext().ensureActive()
            val size=input.readInt()
            require(size in 1..128*1024 && size<=input.available())
            val frame=ByteArray(size).also(input::readFully)
            frames.add(requireNotNull(BitmapFactory.decodeByteArray(frame,0,frame.size,options)))
            if(frames.size==1 || frames.size%16==0) onFrames(frames.toList())
        }
        require(input.available()==0)
        frames
    }
    private fun key(author: String,file: Attachment,large: Boolean) = "preview-" + digest("$author:${file.id}:${file.sha256}:$large:v1".toByteArray())
    fun peek(author: String,file: Attachment,large: Boolean,still:Boolean=false): Drawable? = memory.get(key(author,file,large)+(if(still) "-still" else ""))?.state?.newDrawable()?.mutate()

    suspend fun load(author: String,file: Attachment,large: Boolean,still:Boolean=false,original: suspend ()->ByteArray): Drawable = withContext(Dispatchers.IO) {
        mutex.withLock {
            peek(author,file,large,still)?.let { return@withLock it }
            val sourceKey=key(author,file,large)
            val name = sourceKey+(if(still) "-still" else "")
            val stored = File(disk,"$name.enc")
            val configure=ImageDecoder.OnHeaderDecodedListener { decoder,info,_ ->
                val factor = minOf(1f,(if(large) 2048f else 720f)/maxOf(info.size.width,info.size.height))
                decoder.setTargetSize(maxOf(1,(info.size.width*factor).toInt()),maxOf(1,(info.size.height*factor).toInt()))
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
            fun decode(bytes:ByteArray):Drawable {
                val input=ImageDecoder.createSource(ByteBuffer.wrap(bytes))
                return if(still) BitmapDrawable(contextResources,ImageDecoder.decodeBitmap(input,configure)) else ImageDecoder.decodeDrawable(input,configure)
            }
            val cached = if(files.exists(name)) runCatching { decode(files.read(name)) }.getOrNull() else null
            var source: ByteArray? = null
            val drawable = cached ?: decode(animatedBytes.get(sourceKey) ?: original().also { source = it })
            if(drawable is android.graphics.drawable.AnimatedImageDrawable) source?.let { animatedBytes.put(name,it) }
            if(cached != null) stored.setLastModified(System.currentTimeMillis())
            if(!large && cached == null && drawable is BitmapDrawable) {
                // Cache failures (including eviction by Android) must not prevent viewing originals.
                runCatching {
                    val bytes = ByteArrayOutputStream().use { output -> drawable.bitmap.compress(if(drawable.bitmap.hasAlpha()) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG,85,output); output.toByteArray() }
                    if(bytes.size <= 8 * 1024 * 1024) {
                        disk.mkdirs()
                        val previousSize=stored.length()
                        files.write(name,bytes)
                        accountPreviewWrite(stored.length()-previousSize)
                    }
                }
            }
            (drawable as? BitmapDrawable)?.constantState?.let { state ->
                val size = drawable.bitmap.allocationByteCount
                memory.put(name,Entry(state,size))
            }
            drawable
        }
    }
    // Updated under mutex. Android can evict files independently, so refresh the estimate at each trim.
    private var previewBytes:Long?=null
    private fun accountPreviewWrite(delta:Long) {
        fun entries()=disk.listFiles().orEmpty().filter { it.isFile && it.name.startsWith("preview-") }
        val estimate=previewBytes?.plus(delta) ?: entries().sumOf { it.length() }
        previewBytes=estimate
        if(estimate<=64L*1024*1024) return
        val files=entries().sortedBy { it.lastModified() }
        var total=files.sumOf { it.length() }
        for(file in files) {
            if(total<=56L*1024*1024) break
            val size=file.length()
            if(file.delete()) total-=size
        }
        previewBytes=total
    }
    private val waveLock=Mutex()
    private val waves=LruCache<String,ByteArray>(160)
    fun peekWaveform(hash:String):ByteArray?=waves.get(hash)
    suspend fun readWaveform(hash:String):ByteArray?=withContext(Dispatchers.IO) { waveLock.withLock {
        val key="wave-v1-$hash"
        waves.get(hash) ?: runCatching { if(files.exists(key)) files.read(key) else null }.getOrNull()?.also {waves.put(hash,it)}
    } }
    suspend fun storeWaveform(hash:String,bytes:ByteArray)=withContext(Dispatchers.IO) { waveLock.withLock {
        waves.put(hash,bytes)
        runCatching {disk.mkdirs();files.write("wave-v1-$hash",bytes)}
        Unit
    } }
    private fun gifKey(hash:String):String {
        require(hash.matches(Regex("[0-9a-f]{64}")))
        return "file-gif-"+hash
    }
    suspend fun saveGif(bytes:ByteArray)=withContext(Dispatchers.IO) { mutex.withLock {
        require(bytes.size>=6 && bytes.copyOfRange(0,6).toString(Charsets.US_ASCII) in setOf("GIF87a","GIF89a")) { "Это не GIF-анимация" }
        disk.mkdirs()
        files.write(gifKey(digest(bytes)),bytes)
    } }
    suspend fun savedGifs()=withContext(Dispatchers.IO) { mutex.withLock {
        disk.listFiles().orEmpty().filter { it.name.matches(Regex("file-gif-[0-9a-f]{64}[.]enc")) }
            .sortedByDescending { it.lastModified() }.map { it.name.removePrefix("file-gif-").removeSuffix(".enc") }
    } }
    suspend fun gifBytes(hash:String)=withContext(Dispatchers.IO) { mutex.withLock { files.read(gifKey(hash)) } }
    suspend fun removeGif(hash:String)=withContext(Dispatchers.IO) { mutex.withLock { files.delete(gifKey(hash)) } }
    suspend fun sizes(): Pair<Long,Long> = withContext(Dispatchers.IO) { mutex.withLock {
        val originalBytes=originalsLock.withLock { originals.listFiles().orEmpty().filter { it.isFile }.sumOf { it.length() } }
        (disk.listFiles().orEmpty().filter { it.isFile }.sumOf { it.length() } + originalBytes) to
            (memory.size().toLong() + animatedBytes.size() + circleFrames.size())
    } }
    suspend fun clear(keepGifs:Boolean=false) = withContext(Dispatchers.IO) { mutex.withLock {
        waveLock.withLock {
        waves.evictAll(); memory.evictAll(); animatedBytes.evictAll(); circleFrames.evictAll(); circleCacheGeneration++; previewBytes=null
        originalsLock.withLock { clearOriginalsLocked() }
        disk.listFiles()?.filter { it.isFile && (!keepGifs || !it.name.startsWith("file-gif-")) }?.forEach { check(it.delete()) { "Не удалось очистить кэш" } }
        }
    } }
}

