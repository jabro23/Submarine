package app.submarine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.content.Intent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.ui.drawDetailedSubmarine
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Test

class CompactSubmarineTest {
    @Test fun launcherAndNotificationUseTheSameIconChoice() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val intent=Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(context.packageName)
        val original=LauncherIcons.usesPixel(context)
        try {
            for(pixel in listOf(true,false)) {
                LauncherIcons.setPixel(context,pixel)
                val activity=context.packageManager.resolveActivity(intent,0)?.activityInfo
                assertEquals(if(pixel) "app.submarine.LauncherPixel" else "app.submarine.LauncherRounded",activity?.name)
                assertEquals(if(pixel) R.drawable.ic_notification_submarine_pixel else R.drawable.ic_notification_submarine,
                    LauncherIcons.notificationIcon(context))
            }
        } finally {
            LauncherIcons.setPixel(context,original)
        }
    }

    @Test fun underwaterMotionChangesBetweenFramesAndLoopsWithoutAJump() {
        val resources=InstrumentationRegistry.getInstrumentation().targetContext.resources
        val far=BitmapFactory.decodeResource(resources,R.drawable.submarine_kelp_far).asImageBitmap()
        val near=BitmapFactory.decodeResource(resources,R.drawable.submarine_kelp_near).asImageBitmap()
        val size=180
        fun frame(phase:Float,rounded:Boolean):IntArray {
            val bitmap=Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888)
            CanvasDrawScope().draw(Density(1f),LayoutDirection.Ltr,Canvas(bitmap.asImageBitmap()),
                Size(size.toFloat(),size.toFloat())) {
                drawDetailedSubmarine(phase,1f,1f,far,near,compact=true,rounded=rounded)
            }
            return IntArray(size*size).also {
                bitmap.getPixels(it,0,size,0,0,size,size)
                bitmap.recycle()
            }
        }
        for(rounded in listOf(false,true)) {
            assertArrayEquals(frame(0f,rounded),frame(1f,rounded))
            assertFalse(frame(.020f,rounded).contentEquals(frame(.021f,rounded)))
        }
        assertFalse(frame(.020f,false).contentEquals(frame(.020f,true)))
    }
}
