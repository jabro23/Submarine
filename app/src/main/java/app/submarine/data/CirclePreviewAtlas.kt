package app.submarine.data

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap

internal const val CIRCLE_PREVIEW_PAGE_FRAMES=16
internal const val CIRCLE_PREVIEW_COLUMNS=4

internal data class CirclePreviewFrame(val image:ImageBitmap,val x:Int=0,val y:Int=0,val size:Int=minOf(image.width,image.height))
internal data class CirclePreview(val frames:List<CirclePreviewFrame>,val allocationBytes:Int)

internal fun circlePreviewPage(frames:List<Bitmap>):Bitmap {
    require(frames.size in 1..CIRCLE_PREVIEW_PAGE_FRAMES)
    if(frames.size==1) return frames.single()
    val columns=minOf(CIRCLE_PREVIEW_COLUMNS,frames.size)
    val rows=(frames.size+columns-1)/columns
    val side=frames.first().width
    val texture=Bitmap.createBitmap(columns*side,rows*side,Bitmap.Config.RGB_565)
    val canvas=Canvas(texture)
    frames.forEachIndexed { index, bitmap ->
        canvas.drawBitmap(bitmap,(index%columns*side).toFloat(),(index/columns*side).toFloat(),null)
    }
    return texture
}

internal fun circlePageFrames(texture:Bitmap,count:Int):List<CirclePreviewFrame> {
    require(count in 1..CIRCLE_PREVIEW_PAGE_FRAMES)
    val columns=minOf(CIRCLE_PREVIEW_COLUMNS,count)
    val side=texture.width/columns
    require(side in 1..256 && texture.width==columns*side && texture.height==(count+columns-1)/columns*side)
    val image=texture.asImageBitmap()
    return List(count) { index -> CirclePreviewFrame(image,index%columns*side,index/columns*side,side) }
}

/** Reuse one GPU texture for each group of adjacent preview frames. */
internal class CirclePreviewAtlas {
    private val frames=ArrayList<CirclePreviewFrame>()
    private var allocationBytes=0

    fun append(bitmaps:List<Bitmap>,complete:Boolean):CirclePreview? {
        val previous=frames.size
        if(frames.isEmpty() && bitmaps.isNotEmpty()) {
            val poster=bitmaps.first()
            frames.add(CirclePreviewFrame(poster.asImageBitmap()))
            allocationBytes+=poster.allocationByteCount
        }
        while(bitmaps.size-frames.size>=CIRCLE_PREVIEW_PAGE_FRAMES || (complete && frames.size<bitmaps.size)) {
            val start=frames.size
            val count=minOf(CIRCLE_PREVIEW_PAGE_FRAMES,bitmaps.size-start)
            val columns=minOf(CIRCLE_PREVIEW_COLUMNS,count)
            val rows=(count+columns-1)/columns
            val side=bitmaps[start].width
            val tileHeight=bitmaps[start].height
            val texture=Bitmap.createBitmap(columns*side,rows*tileHeight,Bitmap.Config.RGB_565)
            allocationBytes+=texture.allocationByteCount
            val canvas=Canvas(texture)
            val image=texture.asImageBitmap()
            for(index in 0 until count) {
                val x=index%columns*side
                val y=index/columns*tileHeight
                canvas.drawBitmap(bitmaps[start+index],x.toFloat(),y.toFloat(),null)
                frames.add(CirclePreviewFrame(image,x,y,side))
            }
        }
        return if(previous==frames.size && !complete) null else CirclePreview(frames.toList(),allocationBytes)
    }
}
