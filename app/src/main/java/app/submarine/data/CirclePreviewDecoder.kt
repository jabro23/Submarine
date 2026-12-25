package app.submarine.data

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaMetadataRetriever
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class CirclePreviewDecoder(bytes:ByteArray):AutoCloseable {
    private val retriever=MediaMetadataRetriever()
    private val duration:Long
    private val sourceFrames:Int
    private val batchSize:Int
    val frameCount:Int
    private val params=if(android.os.Build.VERSION.SDK_INT>=28) MediaMetadataRetriever.BitmapParams().apply { preferredConfig=Bitmap.Config.RGB_565 } else null
    private val paint=Paint(Paint.FILTER_BITMAP_FLAG)

    init {
        try {
            retriever.setDataSource(AudioBytes(bytes))
            fun metadata(key:Int)=requireNotNull(retriever.extractMetadata(key)?.toLongOrNull())
            duration=metadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            sourceFrames=if(android.os.Build.VERSION.SDK_INT>=28) metadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT).toInt() else kotlin.math.ceil(duration.toDouble()*CIRCLE_PREVIEW_FPS/1000).toInt()
            val width=metadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            val height=metadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            require(duration>0 && sourceFrames>0 && width in 1..1920 && height in 1..1920)
            batchSize=(4*1024*1024/(width*height*2)).toInt().coerceIn(1,6)
            frameCount=kotlin.math.ceil(duration.toDouble()*CIRCLE_PREVIEW_FPS/1000).toInt()
        } catch(e:Exception) {
            retriever.release()
            throw e
        }
    }

    private fun sourceIndex(previewIndex:Int)=(previewIndex.toDouble()*1000*sourceFrames/(duration.toDouble()*CIRCLE_PREVIEW_FPS))
        .toInt().coerceIn(0,sourceFrames-1)

    suspend fun read(start:Int,count:Int,awaitIdle:suspend ()->Unit):List<Bitmap> {
        val result=ArrayList<Bitmap>(count)
        val end=start+minOf(count,frameCount-start)
        while(start+result.size<end) {
            currentCoroutineContext().ensureActive()
            awaitIdle()
            if(android.os.Build.VERSION.SDK_INT<28 || params==null) {
                val time=(start+result.size)*1_000_000L/CIRCLE_PREVIEW_FPS
                val frame=requireNotNull(scaledFrame(retriever,time,MediaMetadataRetriever.OPTION_CLOSEST,CIRCLE_PREVIEW_FRAME_SIZE,CIRCLE_PREVIEW_FRAME_SIZE))
                try { result.add(frame.squarePreview(paint)) } finally { frame.recycle() }
                continue
            }
            val first=sourceIndex(start+result.size)
            val requested=minOf(batchSize,sourceIndex(end-1)-first+1)
            val batch=retriever.getFramesAtIndex(first,requested,params)
            check(batch.isNotEmpty())
            try {
                var previous=-1
                while(start+result.size<end) {
                    val index=sourceIndex(start+result.size)-first
                    if(index !in batch.indices) break
                    result.add(if(index==previous) result.last() else batch[index].squarePreview(paint))
                    previous=index
                }
            } finally { batch.forEach(Bitmap::recycle) }
        }
        return result
    }

    override fun close() { retriever.release() }
}

internal suspend fun decodeCirclePreview(bytes:ByteArray,awaitIdle:suspend ()->Unit={},
    onFrames:suspend (List<Bitmap>)->Unit):List<Bitmap> = CirclePreviewDecoder(bytes).use { decoder ->
    val frames=ArrayList<Bitmap>()
    // Bound the in-memory preview only. Streaming uses the full decoder length.
    val limit=minOf(decoder.frameCount,CIRCLE_PREVIEW_MAX_SECONDS*CIRCLE_PREVIEW_FPS)
    while(frames.size<limit) {
        val count=if(frames.isEmpty()) 1 else minOf(CIRCLE_PREVIEW_PAGE_FRAMES,limit-frames.size)
        frames.addAll(decoder.read(frames.size,count,awaitIdle))
        onFrames(frames.toList())
    }
    frames
}

private fun Bitmap.squarePreview(paint:Paint):Bitmap {
    val size=CIRCLE_PREVIEW_FRAME_SIZE
    val side=minOf(width,height)
    val left=(width-side)/2
    val top=(height-side)/2
    val result=Bitmap.createBitmap(size,size,Bitmap.Config.RGB_565)
    Canvas(result).drawBitmap(this,Rect(left,top,left+side,top+side),Rect(0,0,size,size),paint)
    return result
}
