package app.submarine
import android.graphics.Bitmap
import android.graphics.Color
import android.view.MotionEvent
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.ui.ZoomImageView
import org.junit.Assert.*
import org.junit.Test

class AvatarCropTest {
    @Test fun squareCropCoversFrameAndCanPanWithoutInitialZoom() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val source = Bitmap.createBitmap(300,100,Bitmap.Config.ARGB_8888).apply { density = Bitmap.DENSITY_NONE }
            for(x in 0 until 300) for(y in 0 until 100) source.setPixel(x,y,when { x < 100 -> Color.RED; x < 200 -> Color.GREEN; else -> Color.BLUE })
            val view = ZoomImageView(instrumentation.targetContext,fillBounds = true)
            view.setImageBitmap(source); view.layout(0,0,200,200); view.resetZoom()
            val centered = view.cropSquare()
            assertEquals(512,centered.width); assertEquals(512,centered.height)
            assertEquals(Color.GREEN,centered.getPixel(256,256))
            val start = SystemClock.uptimeMillis()
            fun event(time: Long,action: Int,x: Float) { val e = MotionEvent.obtain(start,time,action,x,100f,0); view.onTouchEvent(e); e.recycle() }
            event(start,MotionEvent.ACTION_DOWN,50f)
            event(start+30,MotionEvent.ACTION_MOVE,100f)
            event(start+60,MotionEvent.ACTION_MOVE,250f)
            event(start+80,MotionEvent.ACTION_UP,250f)
            val moved = view.cropSquare()
            assertEquals(Color.RED,moved.getPixel(256,256))
            centered.recycle(); moved.recycle(); view.setImageDrawable(null); source.recycle()
        }
    }
}
