package app.submarine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import org.junit.Test

class CompactSubmarineTest {
    @Test fun underwaterMotionChangesBetweenFramesAndLoopsWithoutAJump() {
        val resources=InstrumentationRegistry.getInstrumentation().targetContext.resources
        val far=BitmapFactory.decodeResource(resources,R.drawable.submarine_kelp_far).asImageBitmap()
        val near=BitmapFactory.decodeResource(resources,R.drawable.submarine_kelp_near).asImageBitmap()
        val size=180
        fun frame(phase:Float):IntArray {
            val bitmap=Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888)
            CanvasDrawScope().draw(Density(1f),LayoutDirection.Ltr,Canvas(bitmap.asImageBitmap()),
                Size(size.toFloat(),size.toFloat())) {
                drawDetailedSubmarine(phase,1f,1f,far,near,compact=true)
            }
            return IntArray(size*size).also {
                bitmap.getPixels(it,0,size,0,0,size,size)
                bitmap.recycle()
            }
        }
        assertArrayEquals(frame(0f),frame(1f))
        assertFalse(frame(.020f).contentEquals(frame(.021f)))
    }
}
