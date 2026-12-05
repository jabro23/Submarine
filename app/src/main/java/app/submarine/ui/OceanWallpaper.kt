package app.submarine.ui

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader

private val oceanRamps=mapOf(
    "ocean" to intArrayOf(0xff184b69.toInt(),0xff236e87.toInt(),0xff22828e.toInt(),0xff2a9682.toInt()),
    "blue" to intArrayOf(0xff293c8a.toInt(),0xff364ab2.toInt(),0xff235fba.toInt(),0xff287fbd.toInt()),
    "violet" to intArrayOf(0xff702654.toInt(),0xff653bb3.toInt(),0xff455acb.toInt(),0xff3962ad.toInt()),
    "amber" to intArrayOf(0xff713b25.toInt(),0xffac591d.toInt(),0xffbf8428.toInt(),0xffdba84a.toInt()),
    "rose" to intArrayOf(0xff771d45.toInt(),0xffaa345c.toInt(),0xffbb4e47.toInt(),0xffd67767.toInt()),
    "graphite" to intArrayOf(0xff343b46.toInt(),0xff4c5664.toInt(),0xff657586.toInt(),0xff8493a0.toInt())
)

/** Reuse the two alpha masks for every palette while keeping unpainted pixels pure black. */
internal fun renderOceanWallpaper(resources:Resources,maskResource:Int,palette:String):Bitmap? {
    val mask=BitmapFactory.decodeResource(resources,maskResource) ?: return null
    try {
        val wallpaper=Bitmap.createBitmap(mask.width,mask.height,Bitmap.Config.ARGB_8888)
        val canvas=Canvas(wallpaper)
        val paint=Paint().apply {
            shader=LinearGradient(
                0f,mask.height*.08f,mask.width*.95f,mask.height.toFloat(),
                oceanRamps[palette] ?: oceanRamps.getValue("ocean"),
                floatArrayOf(0f,.26f,.63f,1f),Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f,0f,mask.width.toFloat(),mask.height.toFloat(),paint)
        paint.shader=null
        paint.xfermode=PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        canvas.drawBitmap(mask,0f,0f,paint)
        canvas.drawColor(Color.BLACK,PorterDuff.Mode.DST_OVER)
        return wallpaper
    } finally { mask.recycle() }
}
