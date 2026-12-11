package app.submarine.widget

import android.graphics.*
import android.util.LruCache
import android.util.SizeF

internal object WidgetGlass {
    private val backgrounds=LruCache<String,Bitmap>(8)

    @Synchronized fun background(light:Boolean,glass:Boolean,transparency:Int,softness:Int,aspect:Float?=null,
        cardSize:SizeF?=null):Bitmap {
        val key="$light/$glass/$transparency/$softness/$aspect/$cardSize"
        backgrounds.get(key)?.let { return it }
        val width=cardSize?.width ?: 480f
        val height=cardSize?.height ?: 240f
        val scale=if(cardSize==null) 1f else 480f/maxOf(width,height)
        val image=Bitmap.createBitmap(kotlin.math.ceil(width*scale).toInt().coerceAtLeast(1),
            kotlin.math.ceil(height*scale).toInt().coerceAtLeast(1),Bitmap.Config.ARGB_8888)
        val canvas=Canvas(image)
        canvas.scale(image.width/width,image.height/height)
        val inset=if(cardSize==null) 1f else .65f.coerceAtMost(minOf(width,height)/4)
        val bounds=RectF(inset,inset,width-inset,height-inset)
        val paint=Paint(Paint.ANTI_ALIAS_FLAG)
        val ry=cardSize?.let { 20f.coerceAtMost(minOf(bounds.width(),bounds.height())/2) }
            ?: if(aspect==null) 31f else bounds.height()/2
        val rx=aspect?.let { (ry*2/it).coerceAtMost(bounds.width()/2) } ?: ry
        val corners=Path().apply { addRoundRect(bounds,rx,ry,Path.Direction.CW) }
        canvas.clipPath(corners)
        val alpha=255*(100-transparency.coerceIn(0,100))/100
        paint.color=if(light) Color.argb(alpha,232,248,247) else Color.argb(alpha,18,40,52)
        canvas.drawRect(bounds,paint)
        if(glass && alpha>0) {
            val shine=(alpha/90f).coerceAtMost(1f)
            val radius=if(cardSize==null) 95f+softness.coerceIn(0,100)*2.8f
                else 42f+softness.coerceIn(0,100)*1.25f
            paint.shader=RadialGradient(if(cardSize==null) 35f else 16f,if(cardSize==null) -12f else -5f,radius,
                if(light) 0xcaffffff.toInt() else 0x8065bdc8.toInt(),Color.TRANSPARENT,Shader.TileMode.CLAMP)
            paint.alpha=(255*shine).toInt()
            canvas.drawRect(bounds,paint)
            paint.shader=RadialGradient(width-(if(cardSize==null) 20f else 9f),height+1f,radius*.7f,
                if(light) 0x585dcacb else 0x467c9ef9,Color.TRANSPARENT,Shader.TileMode.CLAMP)
            canvas.drawRect(bounds,paint)
            paint.shader=LinearGradient(0f,0f,0f,height+5f,
                intArrayOf(0xbbffffff.toInt(),0x25ffffff,0x555be2dc),null,Shader.TileMode.CLAMP)
            paint.style=Paint.Style.STROKE
            paint.strokeWidth=if(cardSize==null) 3f else 1.3f
            canvas.drawRoundRect(bounds,rx,ry,paint)
        }
        backgrounds.put(key,image)
        return image
    }
}
