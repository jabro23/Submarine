package app.submarine.data

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaMetadataRetriever
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Read consecutive frame batches while keeping only the small preview bitmaps. */
internal suspend fun decodeCirclePreview(bytes:ByteArray,onFrames:suspend (List<Bitmap>)->Unit):List<Bitmap> {
    val frames=ArrayList<Bitmap>(CIRCLE_PREVIEW_FPS*CIRCLE_PREVIEW_MAX_SECONDS)
    val retriever=MediaMetadataRetriever()
    try {
        retriever.setDataSource(AudioBytes(bytes))
        val duration=retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toLongOrNull()?.takeIf { it>0 } ?: return emptyList()
        val frameCount=retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)
            ?.toIntOrNull()?.takeIf { it>0 } ?: return emptyList()
        val width=retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            ?.toIntOrNull()?.takeIf { it in 1..1920 } ?: return emptyList()
        val height=retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            ?.toIntOrNull()?.takeIf { it in 1..1920 } ?: return emptyList()
        val maxFrames=((duration.coerceAtMost(CIRCLE_PREVIEW_MAX_SECONDS*1000L)*CIRCLE_PREVIEW_FPS+999)/1000).toInt()
        val batchSize=(4*1024*1024/(width*height*2)).coerceIn(1,16)
        val params=MediaMetadataRetriever.BitmapParams().apply { preferredConfig=Bitmap.Config.RGB_565 }
        val paint=Paint(Paint.FILTER_BITMAP_FLAG)
        fun sourceIndex(previewIndex:Int)=(previewIndex*1000L*frameCount/(duration*CIRCLE_PREVIEW_FPS))
            .coerceIn(0L,frameCount-1L).toInt()

        while(frames.size<maxFrames) {
            currentCoroutineContext().ensureActive()
            val first=sourceIndex(frames.size)
            val requested=if(frames.isEmpty()) 1 else minOf(batchSize,frameCount-first)
            val batch=retriever.getFramesAtIndex(first,requested,params)
            if(batch.isEmpty()) break
            try {
                var lastIndex=-1
                while(frames.size<maxFrames) {
                    val index=sourceIndex(frames.size)-first
                    if(index !in batch.indices) break
                    if(index==lastIndex) frames.add(frames.last())
                    else {
                        currentCoroutineContext().ensureActive()
                        frames.add(batch[index].squarePreview(paint))
                        lastIndex=index
                    }
                }
            } finally { batch.forEach(Bitmap::recycle) }
            onFrames(frames.toList())
        }
    } catch(e:CancellationException) { throw e }
    catch(_:Exception) { /* A device that cannot decode the preview can still show the poster. */ }
    finally { retriever.release() }
    return frames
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