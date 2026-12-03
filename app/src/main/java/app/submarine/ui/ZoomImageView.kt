package app.submarine.ui

import android.content.Context
import android.graphics.Matrix
import android.graphics.RectF
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.ImageView

/** Fit initially; pinch around the fingers, drag within the image bounds, double-tap to reset. */
class ZoomImageView(context: Context,private val fillBounds: Boolean = false) : ImageView(context) {
    private val transform = Matrix()
    var pageSwipe: ((Int)->Unit)? = null
    var pageDrag: ((Float)->Unit)? = null
    private var lastX=0f
    private var dragging=false
    private var startX=0f; private var startY=0f; private var single=false
    private var zoom = 1f
    init { scaleType = ScaleType.MATRIX }
    fun replaceImage(next: android.graphics.drawable.Drawable) {
        val previous=drawable
        setImageDrawable(next)
        if(previous==null || width==0 || height==0) { resetZoom(); return }
        transform.preScale(previous.intrinsicWidth.toFloat()/next.intrinsicWidth.coerceAtLeast(1),
            previous.intrinsicHeight.toFloat()/next.intrinsicHeight.coerceAtLeast(1))
        imageMatrix=transform
    }
    fun resetZoom() {
        val image = drawable ?: return
        if(width == 0 || height == 0) return
        zoom = 1f
        transform.setRectToRect(RectF(0f,0f,image.intrinsicWidth.toFloat(),image.intrinsicHeight.toFloat()),RectF(0f,0f,width.toFloat(),height.toFloat()),Matrix.ScaleToFit.CENTER)
        if(fillBounds) {
            val factor = maxOf(width.toFloat()/image.intrinsicWidth,height.toFloat()/image.intrinsicHeight)
            transform.setScale(factor,factor)
            transform.postTranslate((width-image.intrinsicWidth*factor)/2,(height-image.intrinsicHeight*factor)/2)
        }
        imageMatrix = transform
    }
    fun cropSquare(): android.graphics.Bitmap {
        val source = (drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap ?: error("Фото ещё загружается")
        require(width > 0 && height > 0)
        val output = android.graphics.Bitmap.createBitmap(512,512,android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(output)
        canvas.drawColor(android.graphics.Color.BLACK)
        canvas.scale(512f/width,512f/height)
        canvas.concat(transform)
        canvas.drawBitmap(source,null,RectF(0f,0f,drawable.intrinsicWidth.toFloat(),drawable.intrinsicHeight.toFloat()),android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG))
        return output
    }
    private fun constrain() {
        val image = drawable ?: return
        val bounds = RectF(0f,0f,image.intrinsicWidth.toFloat(),image.intrinsicHeight.toFloat())
        transform.mapRect(bounds)
        val dx = if(bounds.width() <= width) (width-bounds.width())/2-bounds.left else when { bounds.left > 0 -> -bounds.left; bounds.right < width -> width-bounds.right; else -> 0f }
        val dy = if(bounds.height() <= height) (height-bounds.height())/2-bounds.top else when { bounds.top > 0 -> -bounds.top; bounds.bottom < height -> height-bounds.bottom; else -> 0f }
        transform.postTranslate(dx,dy); imageMatrix = transform
    }
    private val scale = ScaleGestureDetector(context,object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val next = (zoom*detector.scaleFactor).coerceIn(1f,6f)
            transform.postScale(next/zoom,next/zoom,detector.focusX,detector.focusY)
            zoom = next; constrain(); return true
        }
    })
    private val gestures = GestureDetector(context,object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean { performClick(); return true }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if(zoom > 1.1f) resetZoom() else { transform.postScale(3f,3f,e.x,e.y); zoom = 3f; constrain() }
            return true
        }
        override fun onScroll(e1: MotionEvent?,e2: MotionEvent,distanceX: Float,distanceY: Float): Boolean {
            if(!scale.isInProgress && (zoom > 1f || fillBounds)) { transform.postTranslate(-distanceX,-distanceY); constrain() }
            return true
        }
    })
    override fun onSizeChanged(w: Int,h: Int,oldw: Int,oldh: Int) { super.onSizeChanged(w,h,oldw,oldh); resetZoom() }
    override fun onTouchEvent(event: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(event.actionMasked != MotionEvent.ACTION_UP && event.actionMasked != MotionEvent.ACTION_CANCEL)
        when(event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { dragging=false; lastX=event.rawX; startX=event.rawX; startY=event.rawY; single=zoom==1f }
            MotionEvent.ACTION_MOVE -> if(single && zoom==1f && pageDrag!=null) {
                val dx=event.rawX-startX
                if(!dragging && kotlin.math.abs(dx)>android.view.ViewConfiguration.get(context).scaledTouchSlop && kotlin.math.abs(dx)>kotlin.math.abs(event.rawY-startY)) dragging=true
                if(dragging) { pageDrag?.invoke(event.rawX-lastX); lastX=event.rawX }
            }
            MotionEvent.ACTION_POINTER_DOWN,MotionEvent.ACTION_CANCEL -> {
                if(dragging) pageSwipe?.invoke(0)
                dragging=false; single=false
            }
            MotionEvent.ACTION_UP -> {
                val dx=event.rawX-startX
                if(single && zoom==1f && kotlin.math.abs(dx)>48*resources.displayMetrics.density && kotlin.math.abs(dx)>1.5f*kotlin.math.abs(event.rawY-startY))
                    pageSwipe?.invoke(if(dx<0) 1 else -1)
                else if(dragging) pageSwipe?.invoke(0)
                dragging=false
            }
        }
        scale.onTouchEvent(event); gestures.onTouchEvent(event)
        return true
    }
    override fun performClick(): Boolean = super.performClick()
}

