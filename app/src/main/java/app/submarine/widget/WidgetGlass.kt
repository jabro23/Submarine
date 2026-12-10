package app.submarine.widget

import android.graphics.*
import android.util.LruCache

internal object WidgetGlass {
    private val backgrounds=LruCache<String,Bitmap>(8)

    @Synchronized fun background(light:Boolean,glass:Boolean,transparency:Int,softness:Int,aspect:Float?=null):Bitmap {
        val key="$light/$glass/$transparency/$softness/$aspect"
        backgrounds.get(key)?.let { return it }
        val image=Bitmap.createBitmap(480,240,Bitmap.Config.ARGB_8888)
        val canvas=Canvas(image)
        val bounds=RectF(1f,1f,479f,239f)
        val paint=Paint(Paint.ANTI_ALIAS_FLAG)
        val ry=if(aspect==null) 31f else bounds.height()/2
        val rx=aspect?.let { (ry*2/it).coerceAtMost(bounds.width()/2) } ?: ry
        val corners=Path().apply { addRoundRect(bounds,rx,ry,Path.Direction.CW) }
        canvas.clipPath(corners)
        val alpha=255*(100-transparency.coerceIn(0,100))/100
        paint.color=if(light) Color.argb(alpha,232,248,247) else Color.argb(alpha,18,40,52)
        canvas.drawRect(bounds,paint)
        if(glass && alpha>0) {
            val shine=(alpha/90f).coerceAtMost(1f)
            val radius=95f+softness.coerceIn(0,100)*2.8f
            paint.shader=RadialGradient(35f,-12f,radius,
                if(light) 0xcaffffff.toInt() else 0x8065bdc8.toInt(),Color.TRANSPARENT,Shader.TileMode.CLAMP)
            paint.alpha=(255*shine).toInt()
            canvas.drawRect(bounds,paint)
            paint.shader=RadialGradient(460f,241f,radius*.7f,
                if(light) 0x585dcacb else 0x467c9ef9,Color.TRANSPARENT,Shader.TileMode.CLAMP)
            canvas.drawRect(bounds,paint)
            paint.shader=LinearGradient(0f,0f,0f,245f,
                intArrayOf(0xbbffffff.toInt(),0x25ffffff,0x555be2dc),null,Shader.TileMode.CLAMP)
            paint.style=Paint.Style.STROKE
            paint.strokeWidth=3f
            canvas.drawRoundRect(bounds,rx,ry,paint)
        }
        backgrounds.put(key,image)
        return image
    }
}
