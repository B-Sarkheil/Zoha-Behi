package com.behi.zoha

import android.content.Context
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView

/**
 * ImageView with pinch-zoom (around the fingers), two-finger pan, one-finger pan while zoomed,
 * and double-tap zoom.
 * When the image is not zoomed, a horizontal fling calls [onSwipe] (+1 = next, -1 = previous).
 * A single tap calls [onTap].
 */
class ZoomImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : AppCompatImageView(context, attrs) {

    var onSwipe: ((Int) -> Unit)? = null
    var onTap: (() -> Unit)? = null

    private val drawMatrix = Matrix()
    private val values = FloatArray(9)
    private var baseScale = 1f
    private val maxZoomFactor = 5f
    private val doubleTapFactor = 2.5f

    // Pan tracking: average position of all active fingers.
    private var lastFocusX = 0f
    private var lastFocusY = 0f
    private var lastPointerCount = 0

    // True if a pinch happened in the current gesture (blocks the swipe-to-next-photo fling).
    private var scaledInGesture = false

    private val minSwipeDistance = 100f * resources.displayMetrics.density / 2.75f

    private val scaleDetector = ScaleGestureDetector(context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                scaledInGesture = true
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val current = currentScale()
                val target = (current * detector.scaleFactor)
                    .coerceIn(baseScale, baseScale * maxZoomFactor)
                val factor = target / current
                drawMatrix.postScale(factor, factor, detector.focusX, detector.focusY)
                fixTranslation()
                imageMatrix = drawMatrix
                return true
            }
        }).apply {
        // Quick-scale conflicts with double-tap zoom.
        isQuickScaleEnabled = false
    }

    private val gestureDetector = GestureDetector(context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                onTap?.invoke()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (isZoomed()) {
                    fitToView()
                } else {
                    drawMatrix.postScale(doubleTapFactor, doubleTapFactor, e.x, e.y)
                    fixTranslation()
                    imageMatrix = drawMatrix
                }
                return true
            }

            override fun onFling(
                e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float
            ): Boolean {
                if (e1 == null || scaledInGesture || isZoomed()) return false
                val dx = e2.x - e1.x
                val dy = e2.y - e1.y
                if (Math.abs(dx) < minSwipeDistance || Math.abs(dx) < Math.abs(dy)) return false
                onSwipe?.invoke(if (dx < 0) 1 else -1)
                return true
            }
        }).apply {
        setIsLongpressEnabled(false)
    }

    init {
        scaleType = ScaleType.MATRIX
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        fitToView()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        fitToView()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        val action = event.actionMasked
        // The finger that is being lifted must not count in the focus point.
        val skipIndex = if (action == MotionEvent.ACTION_POINTER_UP) event.actionIndex else -1
        var sumX = 0f
        var sumY = 0f
        var n = 0
        for (i in 0 until event.pointerCount) {
            if (i == skipIndex) continue
            sumX += event.getX(i)
            sumY += event.getY(i)
            n++
        }
        if (n == 0) return true
        val fx = sumX / n
        val fy = sumY / n

        when (action) {
            MotionEvent.ACTION_DOWN -> {
                scaledInGesture = false
                parent?.requestDisallowInterceptTouchEvent(true)
                lastFocusX = fx
                lastFocusY = fy
                lastPointerCount = n
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                // Finger count changed: restart tracking so the image does not jump.
                lastFocusX = fx
                lastFocusY = fy
                lastPointerCount = n
            }
            MotionEvent.ACTION_MOVE -> {
                if (n == lastPointerCount && (isZoomed() || n > 1)) {
                    drawMatrix.postTranslate(fx - lastFocusX, fy - lastFocusY)
                    fixTranslation()
                    imageMatrix = drawMatrix
                }
                lastFocusX = fx
                lastFocusY = fy
                lastPointerCount = n
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                lastPointerCount = 0
            }
        }
        return true
    }

    private fun currentScale(): Float {
        drawMatrix.getValues(values)
        return values[Matrix.MSCALE_X]
    }

    private fun isZoomed(): Boolean = currentScale() > baseScale * 1.01f

    /** Resets the matrix so the whole image is visible and centered. */
    private fun fitToView() {
        val d = drawable ?: return
        val vw = width.toFloat()
        val vh = height.toFloat()
        val dw = d.intrinsicWidth.toFloat()
        val dh = d.intrinsicHeight.toFloat()
        if (vw <= 0f || vh <= 0f || dw <= 0f || dh <= 0f) return
        baseScale = Math.min(vw / dw, vh / dh)
        drawMatrix.reset()
        drawMatrix.postScale(baseScale, baseScale)
        drawMatrix.postTranslate((vw - dw * baseScale) / 2f, (vh - dh * baseScale) / 2f)
        imageMatrix = drawMatrix
    }

    /** Keeps the image inside the view (centered when smaller than the view). */
    private fun fixTranslation() {
        val d = drawable ?: return
        val rect = RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
        drawMatrix.mapRect(rect)
        val vw = width.toFloat()
        val vh = height.toFloat()
        val tx = when {
            rect.width() <= vw -> (vw - rect.width()) / 2f - rect.left
            rect.left > 0f -> -rect.left
            rect.right < vw -> vw - rect.right
            else -> 0f
        }
        val ty = when {
            rect.height() <= vh -> (vh - rect.height()) / 2f - rect.top
            rect.top > 0f -> -rect.top
            rect.bottom < vh -> vh - rect.bottom
            else -> 0f
        }
        drawMatrix.postTranslate(tx, ty)
    }
}