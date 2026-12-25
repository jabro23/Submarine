package app.submarine.data

import android.content.Context
import android.content.ContextWrapper
import android.app.ActivityManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.LruCache
import android.util.AtomicFile
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntSize
import app.submarine.core.Attachment
import app.submarine.core.MAX_ATTACHMENT
import app.submarine.core.isGif
import app.submarine.core.isVideoCircle
import app.submarine.net.digest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal val attachmentCacheRetentionOptions = listOf(1,24,168,720,0)
internal const val CIRCLE_PREVIEW_FPS=24
internal const val CIRCLE_PREVIEW_MAX_SECONDS=10
internal const val CIRCLE_PREVIEW_FRAME_SIZE=192
private const val CIRCLE_PREVIEW_MAX_FRAMES=CIRCLE_PREVIEW_FPS*CIRCLE_PREVIEW_MAX_SECONDS
private const val CIRCLE_PREVIEW_MAX_BYTES=5*1024*1024
private const val ORIGINAL_CACHE_LIMIT = 128L * 1024 * 1024
private const val ORIGINAL_CACHE_FILES = 1024
private const val MILLIS_PER_HOUR = 60 * 60 * 1000L
private const val GIF_LIBRARY_MAX_ENTRIES = 1024
private const val GIF_LIBRARY_MAX_BYTES = 256L * 1024 * 1024
private const val GIF_LIBRARY_HEADER = "submarine-gif-library-v1"
private const val GIF_LIBRARY_END = "complete"
private val GIF_LIBRARY_ENTRY = Regex("gifs/([0-9a-f]{64})[.]gif")
private val GIF_LIBRARY_FILE = Regex("file-gif-[0-9a-f]{64}[.]enc")

/** Disposable copies and previews. Original attachments remain in the encrypted message vault. */
class AttachmentCache(private val context: Context) {
    private val contextResources=context.resources
    private val playedGifs=context.getSharedPreferences("gif-first-play",Context.MODE_PRIVATE)
    private val gifUsage=context.getSharedPreferences("gif-library-usage",Context.MODE_PRIVATE)
    private val libraryPosters=object:LruCache<String,Bitmap>(8*1024*1024) {
        override fun sizeOf(key:String,value:Bitmap)=value.allocationByteCount
    }
    private val libraryPosterWorker=Dispatchers.IO.limitedParallelism(2)
    private val dimensionsStore=context.getSharedPreferences("attachment-preview-dimensions",Context.MODE_PRIVATE)
    private val previewDimensions=LruCache<String,IntSize>(2048)

    internal fun warmPreviewDimensions() {
        // Wait for SharedPreferences to load on the repository worker before opening a chat.
        dimensionsStore.contains("")
    }

    private fun dimensionsKey(author:String,file:Attachment)=
        if(file.sha256.length==64 && file.sha256.all { it in '0'..'9' || it in 'a'..'f' }) file.sha256 else key(author,file,false)

    internal fun peekPreviewDimensions(author:String,file:Attachment):IntSize? {
        val key=dimensionsKey(author,file)
        previewDimensions.get(key)?.let { return it }
        val packed=dimensionsStore.getLong(key,0L)
        val width=(packed ushr 32).toInt()
        val height=packed.toInt()
        return if(width>0 && height>0) IntSize(width,height).also { previewDimensions.put(key,it) } else null
    }

    internal fun indexMediaHeader(author:String,file:Attachment,bytes:ByteArray) {
        if(file.mime.startsWith("video/") && !file.isVideoCircle) {
            if(peekPreviewDimensions(author,file)!=null) return
            try {
                AudioBytes(bytes).use { source ->
                    app.submarine.data.withRetriever { retriever ->
                        retriever.setDataSource(source)
                        val size=videoDisplaySize(retriever) ?: return
                        recordDimensions(author,file,size.width,size.height)
                    }
                }
            } catch(_:Exception) { /* A missing header must not prevent saving the attachment. */ }
            return
        }
        indexImageHeader(author,file,bytes)
    }

    internal fun indexImageHeader(author:String,file:Attachment,bytes:ByteArray) {
        if((!file.mime.startsWith("image/") && !file.isGif) || peekPreviewDimensions(author,file)!=null) return
        if(android.os.Build.VERSION.SDK_INT < 28) {
            val options=legacyBounds(bytes)
            recordDimensions(author,file,options.outWidth,options.outHeight)
            return
        }
        // ImageDecoder reports the oriented display size. Abort before allocating any pixels.
        try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { _,info,_ ->
                recordDimensions(author,file,info.size.width,info.size.height)
                throw HeaderRead
            }
        } catch (_:Exception) {
            // Unsupported images still follow the normal attachment path.
        }
    }

    private object HeaderRead:RuntimeException(null,null,false,false)

    private fun recordPreviewDimensions(author:String,file:Attachment,image:Drawable) {
        recordDimensions(author,file,image.intrinsicWidth,image.intrinsicHeight)
    }

    internal fun recordDimensions(author:String,file:Attachment,width:Int,height:Int) {
        val key=dimensionsKey(author,file)
        if(previewDimensions.get(key)!=null) return
        if(width<=0 || height<=0) return
        previewDimensions.put(key,IntSize(width,height))
        runCatching { dimensionsStore.edit().putLong(key,(width.toLong() shl 32) or height.toLong()).apply() }
    }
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

    internal suspend fun prune(hours: Int, plaintextEnabled: Boolean,keepGifs:Boolean=true) = withContext(Dispatchers.IO) {
        mutex.withLock {
            waveLock.withLock {
                val now=System.currentTimeMillis()
                if(hours>0) {
                    val files=disk.listFiles().orEmpty().filter {
                        it.isFile && (!keepGifs || !it.name.startsWith("file-gif-") && !it.name.startsWith("gif-poster-")) && expired(it,hours,now)
                    }
                    if(files.isNotEmpty()) {
                        files.forEach { it.delete() }
                        files.forEach { entry ->
                            val name=entry.name.removeSuffix(".enc")
                            memory.remove(name)
                            gifPosters.remove(name)
                            if(name.startsWith("wave-v1-")) waves.remove(name.removePrefix("wave-v1-"))
                        }
                        previewGeneration++; previewBytes=null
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
    private val chatPreviewBudget=((context.getSystemService(ActivityManager::class.java)?.memoryClass ?: 192) / 6)
        .coerceIn(32,64)*1024*1024
    private val memory = object : LruCache<String,Entry>(chatPreviewBudget) {
        override fun sizeOf(key: String,value: Entry) = value.bytes
    }
    private val viewerPreviews = object : LruCache<String,Entry>(24 * 1024 * 1024) {
        override fun sizeOf(key:String,value:Entry)=value.bytes
    }
    private val gifPosters = object : LruCache<String,Entry>(16 * 1024 * 1024) {
        override fun sizeOf(key:String,value:Entry)=value.bytes
    }
    private val animatedBytes = object : LruCache<String,ByteArray>(12 * 1024 * 1024) {
        override fun sizeOf(key: String,value: ByteArray) = value.size
    }
    private val circleFrames = object : LruCache<String,CirclePreview>(16 * 1024 * 1024) {
        override fun sizeOf(key:String,value:CirclePreview)=value.allocationBytes
    }
    private val circlePages=object:LruCache<String,Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key:String,value:Bitmap)=value.allocationByteCount
    }
    private val circlePosters=object:LruCache<String,Bitmap>(6 * 1024 * 1024) {
        override fun sizeOf(key:String,value:Bitmap)=value.allocationByteCount
    }
    private var previewGeneration=0L
    internal fun peekCircleFrames(hash:String):List<CirclePreviewFrame>?=circleFrames.get(hash)?.frames
    internal fun peekCirclePoster(hash:String):Bitmap?=circlePosters.get(hash)

    internal suspend fun loadCirclePoster(hash:String,create:suspend ()->Bitmap?):Bitmap? {
        peekCirclePoster(hash)?.let { return it }
        peekCircleFrames(hash)?.firstOrNull()?.let { return it.image.asAndroidBitmap() }
        val name="preview-circle-poster-$CIRCLE_PREVIEW_FRAME_SIZE-$hash"
        val (generation,encoded)=mutex.withLock {
            previewGeneration to runCatching { if(files.exists(name)) files.read(name) else null }.getOrNull()
        }
        val poster=encoded?.let { BitmapFactory.decodeByteArray(it,0,it.size) }
        if(poster!=null) {
            mutex.withLock { if(generation==previewGeneration) circlePosters.put(hash,poster) }
            return poster
        }
        val created=create() ?: return null
        saveCirclePoster(hash,created,generation)
        return created
    }

    private suspend fun saveCirclePoster(hash:String,bitmap:Bitmap,generation:Long) {
        val name="preview-circle-poster-$CIRCLE_PREVIEW_FRAME_SIZE-$hash"
        if(mutex.withLock {
            if(generation!=previewGeneration) true
            else {
                circlePosters.put(hash,bitmap)
                files.exists(name)
            }
        }) return
        val payload=ByteArrayOutputStream().use { buffer ->
            if(!bitmap.compress(Bitmap.CompressFormat.JPEG,78,buffer)) return
            buffer.toByteArray()
        }
        mutex.withLock {
            if(generation==previewGeneration && !files.exists(name)) runCatching {
                files.write(name,payload)
                accountPreviewWrite(File(disk,"$name.enc").length())
            }
        }
    }

    internal suspend fun streamCirclePreview(hash:String,firstFrame:Int,awaitIdle:suspend ()->Unit,
        original:suspend ()->ByteArray,emit:suspend (List<CirclePreviewFrame>)->Unit) {
        peekCircleFrames(hash)?.let { cached ->
            for(start in firstFrame until cached.size step CIRCLE_PREVIEW_PAGE_FRAMES) {
                currentCoroutineContext().ensureActive()
                emit(cached.subList(start,minOf(start+CIRCLE_PREVIEW_PAGE_FRAMES,cached.size)))
            }
            return
        }
        // Cached pages can be replayed during a scroll. Only new decoding and writes wait for idle.
        currentCoroutineContext().ensureActive()
        val prefix="preview-circle-stream-$CIRCLE_PREVIEW_FPS-$CIRCLE_PREVIEW_FRAME_SIZE-$hash"
        val countKey="$prefix-count"
        val generation=mutex.withLock { previewGeneration }
        suspend fun read(name:String)=mutex.withLock {
            runCatching { if(files.exists(name)) files.read(name) else null }.getOrNull()
        }
        suspend fun store(name:String,data:ByteArray) {
            mutex.withLock {
                if(generation!=previewGeneration) return@withLock
                runCatching {
                    val target=File(disk,"$name.enc")
                    val oldSize=target.length()
                    files.write(name,data)
                    accountPreviewWrite(target.length()-oldSize)
                }
            }
        }
        var decoder:CirclePreviewDecoder?=null
        suspend fun openDecoder():CirclePreviewDecoder {
            decoder?.let { return it }
            awaitIdle()
            return withContext(mediaPreviewWorker) { CirclePreviewDecoder(original()).also { decoder=it } }
        }
        try {
            val total=read(countKey)?.decodeToString()?.toIntOrNull()?.takeIf { it>0 } ?: openDecoder().frameCount.also {
                store(countKey,it.toString().encodeToByteArray())
            }
            var start=if(firstFrame==0) 0 else 1+(firstFrame-1)/CIRCLE_PREVIEW_PAGE_FRAMES*CIRCLE_PREVIEW_PAGE_FRAMES
            while(start<total) {
                currentCoroutineContext().ensureActive()
                val count=minOf(total-start,if(start==0) 1 else CIRCLE_PREVIEW_PAGE_FRAMES)
                val pageKey="$prefix-$start"
                val texture=circlePages.get(pageKey) ?: read(pageKey)?.let { bytes ->
                    val options=BitmapFactory.Options().apply { inPreferredConfig=Bitmap.Config.RGB_565 }
                    BitmapFactory.decodeByteArray(bytes,0,bytes.size,options)?.takeIf {
                        runCatching { circlePageFrames(it,count) }.isSuccess
                    }
                }
                val page=texture ?: run {
                    val reader=openDecoder()
                    withContext(mediaPreviewWorker) { circlePreviewPage(reader.read(start,count,awaitIdle)) }
                }
                mutex.withLock {
                    if(generation==previewGeneration) {
                        circlePages.put(pageKey,page)
                        if(start==0) circlePosters.put(hash,page)
                    }
                }
                emit(circlePageFrames(page,count).drop((firstFrame-start).coerceAtLeast(0)))
                if(texture==null) {
                    awaitIdle()
                    val data=ByteArrayOutputStream().use { buffer ->
                        if(page.compress(Bitmap.CompressFormat.JPEG,84,buffer)) buffer.toByteArray() else null
                    }
                    if(data!=null) store(pageKey,data)
                }
                if(start==0) saveCirclePoster(hash,page,generation)
                start+=count
            }
        } finally {
            decoder?.let { withContext(NonCancellable+mediaPreviewWorker) { it.close() } }
        }
    }

    internal suspend fun loadCircleFrames(hash:String,onPreview:suspend (List<CirclePreviewFrame>,Boolean)->Unit={_,_->},
        awaitIdle:suspend ()->Unit={},create:suspend (suspend (List<Bitmap>)->Unit)->List<Bitmap>):List<CirclePreviewFrame> {
        peekCircleFrames(hash)?.let { onPreview(it,true); return it }
        awaitIdle()
        val name="preview-circle-v5-$CIRCLE_PREVIEW_FPS-$hash"
        val legacyName="preview-circle-v4-$CIRCLE_PREVIEW_FPS-$hash"
        val stored=File(disk,"$name.enc")
        val (generation,encoded,legacy)=mutex.withLock {
            fun read(key:String)=runCatching {
                if(files.exists(key)) files.read(key).takeIf { it.size<=CIRCLE_PREVIEW_MAX_BYTES } else null
            }.getOrNull()
            val current=read(name)
            Triple(previewGeneration,current,if(current==null) read(legacyName) else null)
        }
        val cached=try { encoded?.let { decodeCirclePages(it,onPreview,awaitIdle) } }
        catch(e:CancellationException) { throw e }
        catch(_:Exception) { null }
        val preview=cached ?: run {
            var atlas=CirclePreviewAtlas()
            val progress:suspend (List<Bitmap>)->Unit={ bitmaps ->
                atlas.append(bitmaps,false)?.let { onPreview(it.frames,false) }
                if(bitmaps.size==1) saveCirclePoster(hash,bitmaps.first(),generation)
            }
            val old=try { legacy?.let { decodeCircleFrames(it,progress,awaitIdle) } }
            catch(e:CancellationException) { throw e }
            catch(_:Exception) { atlas=CirclePreviewAtlas(); null }
            val frames=old ?: create(progress)
            if(frames.isEmpty()) return emptyList()
            saveCirclePoster(hash,frames.first(),generation)
            checkNotNull(atlas.append(frames,true))
        }
        mutex.withLock {
            if(generation==previewGeneration) {
                circleFrames.put(hash,preview)
                if(cached!=null) stored.setLastModified(System.currentTimeMillis())
            }
        }
        onPreview(preview.frames,true)
        val payload=try { if(cached==null) encodeCirclePages(preview,awaitIdle) else null }
        catch(e:CancellationException) { throw e }
        catch(_:Exception) { null }
        if(payload!=null && payload.size<=CIRCLE_PREVIEW_MAX_BYTES) {
            awaitIdle()
            mutex.withLock {
                if(generation==previewGeneration) {
                    runCatching {
                        disk.mkdirs()
                        val previousSize=stored.length()
                        files.write(name,payload)
                        val old=File(disk,"$legacyName.enc")
                        val oldSize=old.length()
                        if(oldSize>0) files.delete(legacyName)
                        accountPreviewWrite(stored.length()-previousSize-(if(old.exists()) 0L else oldSize))
                    }
                }
            }
        }
        return preview.frames
    }

    private suspend fun encodeCirclePages(preview:CirclePreview,awaitIdle:suspend ()->Unit):ByteArray = ByteArrayOutputStream().use { buffer ->
        val frames=preview.frames
        require(frames.size in 1..CIRCLE_PREVIEW_MAX_FRAMES)
        DataOutputStream(buffer).use { output ->
            output.writeInt(frames.size)
            var index=0
            while(index<frames.size) {
                currentCoroutineContext().ensureActive()
                awaitIdle()
                yield()
                val image=frames[index].image
                var end=index+1
                while(end<frames.size && frames[end].image===image) end++
                val jpeg=ByteArrayOutputStream().use { bytes ->
                    check(image.asAndroidBitmap().compress(Bitmap.CompressFormat.JPEG,78,bytes))
                    bytes.toByteArray()
                }
                output.writeInt(end-index)
                output.writeInt(jpeg.size)
                output.write(jpeg)
                index=end
            }
        }
        buffer.toByteArray()
    }

    private suspend fun decodeCirclePages(bytes:ByteArray,
        onPreview:suspend (List<CirclePreviewFrame>,Boolean)->Unit,awaitIdle:suspend ()->Unit):CirclePreview =
        DataInputStream(bytes.inputStream()).use { input ->
            val count=input.readInt()
            require(count in 1..CIRCLE_PREVIEW_MAX_FRAMES)
            val frames=ArrayList<CirclePreviewFrame>(count)
            val options=BitmapFactory.Options().apply { inPreferredConfig=Bitmap.Config.RGB_565 }
            var allocation=0
            while(frames.size<count) {
                currentCoroutineContext().ensureActive()
                awaitIdle()
                val tiles=input.readInt()
                require(tiles in 1..minOf(count-frames.size,CIRCLE_PREVIEW_PAGE_FRAMES))
                val length=input.readInt()
                require(length in 1..input.available())
                val jpeg=ByteArray(length).also(input::readFully)
                val bitmap=requireNotNull(BitmapFactory.decodeByteArray(jpeg,0,jpeg.size,options))
                val columns=minOf(CIRCLE_PREVIEW_COLUMNS,tiles)
                val side=bitmap.width/columns
                require(side in 1..256 && bitmap.width==columns*side && bitmap.height==(tiles+columns-1)/columns*side)
                allocation+=bitmap.allocationByteCount
                val image=bitmap.asImageBitmap()
                repeat(tiles) { index -> frames.add(CirclePreviewFrame(image,index%columns*side,index/columns*side,side)) }
                onPreview(frames.toList(),false)
            }
            require(input.available()==0)
            CirclePreview(frames,allocation)
        }

    private suspend fun decodeCircleFrames(bytes:ByteArray,onFrames:suspend (List<Bitmap>)->Unit,awaitIdle:suspend ()->Unit):List<Bitmap> = DataInputStream(bytes.inputStream()).use { input ->
        val count=input.readInt()
        require(count in 1..CIRCLE_PREVIEW_MAX_FRAMES)
        val frames=ArrayList<Bitmap>(count)
        val options=BitmapFactory.Options().apply { inPreferredConfig=Bitmap.Config.RGB_565 }
        repeat(count) {
            currentCoroutineContext().ensureActive()
            awaitIdle()
            val size=input.readInt()
            require(size in 1..128*1024 && size<=input.available())
            val frame=ByteArray(size).also(input::readFully)
            frames.add(requireNotNull(BitmapFactory.decodeByteArray(frame,0,frame.size,options)))
            if(frames.size%CIRCLE_PREVIEW_PAGE_FRAMES==1) onFrames(frames.toList())
        }
        require(input.available()==0)
        frames
    }
    private fun key(author: String,file: Attachment,large: Boolean) = "preview-" + digest("$author:${file.id}:${file.sha256}:$large:v1".toByteArray())
    private fun previewMemory(file:Attachment,large:Boolean,still:Boolean) =
        if(large) viewerPreviews else if(file.isGif && still) gifPosters else memory
    fun peek(author:String,file:Attachment,large:Boolean,still:Boolean=false):Drawable? =
        previewMemory(file,large,still).get(key(author,file,large)+(if(still) "-still" else ""))?.state?.newDrawable()?.mutate()

    internal suspend fun cachedGifPoster(author:String,file:Attachment):BitmapDrawable? = withContext(cachedMediaWorker) {
        (peek(author,file,false,true) as? BitmapDrawable)?.let { return@withContext it }
        val name=key(author,file,false)+"-still"
        val (generation,encoded)=mutex.withLock {
            previewGeneration to runCatching { if(files.exists(name)) files.read(name) else null }.getOrNull()
        }
        val bytes=encoded ?: return@withContext null
        val bitmap=BitmapFactory.decodeByteArray(bytes,0,bytes.size) ?: return@withContext null
        val poster=BitmapDrawable(contextResources,bitmap)
        mutex.withLock {
            if(generation==previewGeneration) poster.constantState?.let { gifPosters.put(name,Entry(it,bitmap.allocationByteCount)) }
        }
        poster
    }

    suspend fun load(author: String,file: Attachment,large: Boolean,still:Boolean=false,awaitIdle:suspend ()->Unit={},
        onDecoded:suspend (Drawable)->Unit={},original: suspend ()->ByteArray): Drawable = withContext(cachedMediaWorker) {
            peek(author,file,large,still)?.let { return@withContext it }
            val sourceKey=key(author,file,large)
            val name = sourceKey+(if(still) "-still" else "")
            val stored = File(disk,"$name.enc")
            val (generation,encoded)=mutex.withLock {
                previewGeneration to if(files.exists(name)) runCatching { files.read(name) }.getOrNull() else null
            }
            fun decode(bytes:ByteArray,poster:Boolean=still):Drawable {
                if(android.os.Build.VERSION.SDK_INT < 28) {
                    val limit=if(large) 2048 else if(file.isGif && poster) 480 else 720
                    return BitmapDrawable(contextResources,legacyBitmap(bytes,limit))
                }
                val configure=ImageDecoder.OnHeaderDecodedListener { decoder,info,_ ->
                    val side=if(large) 2048f else if(file.isGif && poster) 480f else 720f
                    val factor=minOf(1f,side/maxOf(info.size.width,info.size.height))
                    decoder.setTargetSize(maxOf(1,(info.size.width*factor).toInt()),maxOf(1,(info.size.height*factor).toInt()))
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
                val input=ImageDecoder.createSource(ByteBuffer.wrap(bytes))
                return if(poster) BitmapDrawable(contextResources,ImageDecoder.decodeBitmap(input,configure))
                else ImageDecoder.decodeDrawable(input,configure).also { drawable ->
                    (drawable as? android.graphics.drawable.AnimatedImageDrawable)?.repeatCount=gifRepeatCount(bytes)
                }
            }
            fun cacheBitmap(name:String,bitmap:BitmapDrawable,still:Boolean) {
                bitmap.constantState?.let { previewMemory(file,large,still).put(name,Entry(it,bitmap.bitmap.allocationByteCount)) }
            }
            // Decode cached thumbnails on the bounded cache dispatcher, independently of video extraction.
            val cached=encoded?.let { bytes -> runCatching { decode(bytes) }.getOrNull() }
            if(cached!=null) {
                mutex.withLock {
                    if(generation==previewGeneration) {
                        recordPreviewDimensions(author,file,cached)
                        stored.setLastModified(System.currentTimeMillis())
                        (cached as? BitmapDrawable)?.let { cacheBitmap(name,it,still) }
                    }
                }
                return@withContext cached
            }
            withContext(mediaPreviewWorker) miss@ {
            peek(author,file,large,still)?.let { return@miss it }
            awaitIdle()
            val source=animatedBytes.get(sourceKey) ?: original()
            val drawable=source.let {
                awaitIdle()
                decode(it)
            }
            val posterName="$sourceKey-still"
            val poster=if(!large && file.isGif && !still && gifPosters.get(posterName)==null) {
                awaitIdle()
                runCatching { decode(source,poster=true) as BitmapDrawable }.getOrNull()
            } else null
            mutex.withLock {
                if(generation==previewGeneration) {
                    recordPreviewDimensions(author,file,drawable)
                    if(android.os.Build.VERSION.SDK_INT >= 28 && drawable is android.graphics.drawable.AnimatedImageDrawable) animatedBytes.put(sourceKey,source)
                    (drawable as? BitmapDrawable)?.let { cacheBitmap(name,it,still) }
                    if(poster!=null) cacheBitmap(posterName,poster,true)
                }
            }
            onDecoded(drawable)
            val previewBitmap=poster ?: (drawable as? BitmapDrawable)
            val previewName=if(poster!=null) posterName else name
            val compressed=if(!large && previewBitmap!=null) {
                awaitIdle()
                // Cache failures (including eviction by Android) must not prevent viewing originals.
                runCatching {
                    ByteArrayOutputStream().use { output ->
                        check(previewBitmap.bitmap.compress(if(previewBitmap.bitmap.hasAlpha()) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG,85,output))
                        output.toByteArray().takeIf { it.size <= 8 * 1024 * 1024 }
                    }
                }.getOrNull()
            } else null
            mutex.withLock {
                if(generation!=previewGeneration) return@withLock
                if(compressed!=null) {
                    runCatching {
                        disk.mkdirs()
                        val output=File(disk,"$previewName.enc")
                        val previousSize=output.length()
                        files.write(previewName,compressed)
                        accountPreviewWrite(output.length()-previousSize)
                    }
                }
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
    private fun validateGif(bytes:ByteArray) {
        require(bytes.size in 1..app.submarine.core.MAX_ATTACHMENT)
        if(android.os.Build.VERSION.SDK_INT < 28) {
            val bounds=legacyBounds(bytes)
            require(bounds.outMimeType in setOf("image/gif","image/jpeg","image/png"))
            require(bounds.outWidth in 1..8192 && bounds.outHeight in 1..8192)
            legacyBitmap(bytes,256).recycle()
            return
        }
        android.graphics.ImageDecoder.decodeDrawable(android.graphics.ImageDecoder.createSource(java.nio.ByteBuffer.wrap(bytes))) { decoder,info,_ ->
            require(info.mimeType in setOf("image/gif","image/jpeg","image/png"))
            require(info.size.width in 1..8192 && info.size.height in 1..8192)
            decoder.setTargetSampleSize((maxOf(info.size.width,info.size.height)/256).coerceAtLeast(1))
        }
    }

    suspend fun saveGif(bytes:ByteArray):Boolean=withContext(Dispatchers.IO) { mutex.withLock {
        val key=gifKey(digest(bytes))
        if(files.exists(key)) return@withLock false
        validateGif(bytes)
        disk.mkdirs()
        files.write(key,bytes)
        true
    } }
    private fun gifFiles()=disk.listFiles().orEmpty().filter { it.isFile && GIF_LIBRARY_FILE.matches(it.name) }
    private fun File.gifHash()=name.removePrefix("file-gif-").removeSuffix(".enc")
    suspend fun savedGifs()=withContext(Dispatchers.IO) { mutex.withLock {
        gifFiles().sortedWith(compareByDescending<File> { gifUsage.getLong(it.gifHash(),0L) }
            .thenByDescending { it.lastModified() }.thenBy { it.name }).map { it.gifHash() }
    } }
    internal suspend fun recordGifSend(attachments:List<Attachment>)=withContext(Dispatchers.IO) {
        val hashes=attachments.asSequence().filter { it.isGif }.map { it.sha256 }.toList()
        if(hashes.isEmpty()) return@withContext
        mutex.withLock {
            val editor=gifUsage.edit()
            for((hash,count) in hashes.groupingBy { it }.eachCount()) {
                if(files.exists(gifKey(hash))) editor.putLong(hash,gifUsage.getLong(hash,0L)+count)
            }
            editor.apply()
        }
    }
    suspend fun gifBytes(hash:String)=withContext(Dispatchers.IO) { mutex.withLock { files.read(gifKey(hash)) } }
    private fun libraryPosterKey(hash:String)="gif-poster-"+gifKey(hash).removePrefix("file-gif-")
    internal fun peekLibraryPoster(hash:String):Bitmap?=libraryPosters.get(hash)
    internal suspend fun gifLibraryPoster(hash:String):Bitmap?=withContext(libraryPosterWorker) {
        libraryPosters.get(hash)?.let { return@withContext it }
        val posterKey=libraryPosterKey(hash)
        val cached=mutex.withLock {
            if(files.exists(posterKey)) runCatching { files.read(posterKey) }.getOrNull() else null
        }
        if(cached!=null) BitmapFactory.decodeByteArray(cached,0,cached.size)?.let { image ->
            libraryPosters.put(hash,image);return@withContext image
        }
        val bytes=gifBytes(hash)
        val bitmap=if(android.os.Build.VERSION.SDK_INT < 28) legacyBitmap(bytes,180) else ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder,info,_ ->
            val scale=minOf(1f,180f/maxOf(info.size.width,info.size.height))
            decoder.setTargetSize((info.size.width*scale).toInt().coerceAtLeast(1),(info.size.height*scale).toInt().coerceAtLeast(1))
        }
        val preview=ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }.toByteArray()
        mutex.withLock { if(files.exists(gifKey(hash))) {
            libraryPosters.put(hash,bitmap)
            runCatching { files.write(posterKey,preview) }
        } }
        bitmap
    }
    suspend fun removeGif(hash:String)=withContext(Dispatchers.IO) { mutex.withLock {
        files.delete(gifKey(hash))
        libraryPosters.remove(hash)
        files.delete(libraryPosterKey(hash))
        gifUsage.edit().remove(hash).apply()
    } }

    internal suspend fun gifLibrarySize():Pair<Int,Long> = withContext(Dispatchers.IO) { mutex.withLock {
        val entries=gifFiles()
        entries.size to entries.sumOf { (it.length()-29).coerceAtLeast(0L) }
    } }

    internal suspend fun exportGifLibrary(output:OutputStream,progress:suspend (Int,Int)->Unit)=withContext(Dispatchers.IO) {
        val hashes=savedGifs()
        require(hashes.size<=GIF_LIBRARY_MAX_ENTRIES)
        var total=0L
        ZipOutputStream(output.buffered()).use { zip ->
            zip.putNextEntry(ZipEntry(GIF_LIBRARY_HEADER))
            zip.write(hashes.size.toString().encodeToByteArray())
            zip.closeEntry()
            progress(0,hashes.size)
            for((index,hash) in hashes.withIndex()) {
                currentCoroutineContext().ensureActive()
                val data=gifBytes(hash)
                total+=data.size
                require(total<=GIF_LIBRARY_MAX_BYTES && digest(data)==hash)
                zip.putNextEntry(ZipEntry("gifs/$hash.gif"))
                zip.write(data)
                zip.closeEntry()
                progress(index+1,hashes.size)
            }
            zip.putNextEntry(ZipEntry(GIF_LIBRARY_END))
            zip.closeEntry()
        }
    }

    internal suspend fun importGifLibrary(input:InputStream,progress:suspend (Int,Int)->Unit):Int=withContext(Dispatchers.IO) {
        val staging=Files.createTempDirectory(context.cacheDir.toPath(),"gif-import-").toFile()
        try {
            val staged=EncryptedFiles(object:ContextWrapper(context) { override fun getFilesDir()=staging })
            val keys=linkedSetOf<String>()
            ZipInputStream(input.buffered()).use { zip ->
                require(zip.nextEntry?.name==GIF_LIBRARY_HEADER)
                val count=zip.readGifEntry(8).decodeToString().toIntOrNull()
                require(count!=null && count in 0..GIF_LIBRARY_MAX_ENTRIES)
                var total=0L
                progress(0,count)
                repeat(count) { index ->
                    val hash=GIF_LIBRARY_ENTRY.matchEntire(zip.nextEntry?.name.orEmpty())?.groupValues?.get(1)
                        ?: error("Invalid GIF archive entry")
                    val key=gifKey(hash)
                    require(keys.add(key))
                    val bytes=zip.readGifEntry(minOf(MAX_ATTACHMENT.toLong(),GIF_LIBRARY_MAX_BYTES-total).toInt())
                    require(digest(bytes)==hash)
                    validateGif(bytes)
                    total+=bytes.size
                    staged.write(key,bytes)
                    progress(index+1,count)
                }
                require(zip.nextEntry?.name==GIF_LIBRARY_END && zip.read()==-1 && zip.nextEntry==null)
            }
            mutex.withLock {
                disk.mkdirs()
                val installed=mutableListOf<String>()
                try {
                    for(key in keys) {
                        if(files.exists(key)) continue
                        Files.move(File(staging,"vault/$key.enc").toPath(),File(disk,"$key.enc").toPath())
                        installed.add(key)
                    }
                    installed.size
                } catch(e:Exception) {
                    installed.forEach(files::delete)
                    throw e
                }
            }
        } finally {
            staging.deleteRecursively()
        }
    }

    private suspend fun ZipInputStream.readGifEntry(limit:Int):ByteArray {
        val out=ByteArrayOutputStream()
        val buffer=ByteArray(8192)
        while(true) {
            currentCoroutineContext().ensureActive()
            val size=read(buffer)
            if(size<0) return out.toByteArray()
            require(size<=limit-out.size())
            out.write(buffer,0,size)
        }
    }
    suspend fun sizes(): Pair<Long,Long> = withContext(Dispatchers.IO) { mutex.withLock {
        val originalBytes=originalsLock.withLock { originals.listFiles().orEmpty().filter { it.isFile }.sumOf { it.length() } }
        (disk.listFiles().orEmpty().filter { it.isFile }.sumOf { it.length() } + originalBytes) to
            (memory.size().toLong() + libraryPosters.size() + viewerPreviews.size() + gifPosters.size() + animatedBytes.size() + circleFrames.size() + circlePages.size() + circlePosters.size())
    } }
    suspend fun clear(keepGifs:Boolean=false) = withContext(Dispatchers.IO) { mutex.withLock {
        waveLock.withLock {
        waves.evictAll(); libraryPosters.evictAll(); memory.evictAll(); gifPosters.evictAll(); animatedBytes.evictAll(); circleFrames.evictAll(); circlePages.evictAll()
        viewerPreviews.evictAll(); circlePosters.evictAll()
        previewDimensions.evictAll(); runCatching { dimensionsStore.edit().clear().apply() }
        previewGeneration++; previewBytes=null
        originalsLock.withLock { clearOriginalsLocked() }
        disk.listFiles()?.filter { it.isFile && (!keepGifs || !it.name.startsWith("file-gif-") && !it.name.startsWith("gif-poster-")) }?.forEach { check(it.delete()) { "Не удалось очистить кэш" } }
        }
    } }
}



internal fun videoDisplaySize(retriever:android.media.MediaMetadataRetriever):IntSize? {
    val width=retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: return null
    val height=retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: return null
    if(width<=0 || height<=0) return null
    val rotation=retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
    return if(rotation%180!=0) IntSize(height,width) else IntSize(width,height)
}
