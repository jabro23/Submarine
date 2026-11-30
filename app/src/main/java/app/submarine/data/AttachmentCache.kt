package app.submarine.data

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.LruCache
import app.submarine.core.Attachment
import app.submarine.net.digest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer

/** Disposable previews only. Original attachments remain in the encrypted message vault. */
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
    private data class Entry(val state: Drawable.ConstantState,val bytes: Int)
    private val memory = object : LruCache<String,Entry>(32 * 1024 * 1024) {
        override fun sizeOf(key: String,value: Entry) = value.bytes
    }
    private val animatedBytes = object : LruCache<String,ByteArray>(12 * 1024 * 1024) {
        override fun sizeOf(key: String,value: ByteArray) = value.size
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
        (disk.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L) to (memory.size().toLong() + animatedBytes.size())
    } }
    suspend fun clear(keepGifs:Boolean=false) = withContext(Dispatchers.IO) { mutex.withLock {
        waveLock.withLock {
        waves.evictAll(); memory.evictAll(); animatedBytes.evictAll(); previewBytes=null
        disk.listFiles()?.filter { it.isFile && (!keepGifs || !it.name.startsWith("file-gif-")) }?.forEach { check(it.delete()) { "Не удалось очистить кэш" } }
        }
    } }
}

