package io.github.chrishad95.endoscopeviewer.ui

import android.content.Context
import android.graphics.Matrix
import android.util.AttributeSet
import android.view.TextureView

/**
 * Full-screen preview that letterboxes the camera picture and can rotate, mirror and flip it.
 *
 * A TextureView (unlike a SurfaceView) can apply any transform matrix to its content. The camera
 * frame is first stretched to fill the whole view; the matrix undoes that stretch, turns the
 * frame, and scales it to fit the view without distortion.
 */
class PreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : TextureView(context, attrs) {

    private var contentWidth = 0
    private var contentHeight = 0
    private var orientation = ImageOrientation()

    /** The camera frame size, in pixels. */
    fun setContentSize(width: Int, height: Int) {
        if (width == contentWidth && height == contentHeight) return
        contentWidth = width
        contentHeight = height
        updateTransform()
    }

    fun setOrientation(value: ImageOrientation) {
        if (value == orientation) return
        orientation = value
        updateTransform()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateTransform()
    }

    private fun updateTransform() {
        val viewW = width.toFloat()
        val viewH = height.toFloat()
        if (viewW <= 0f || viewH <= 0f || contentWidth <= 0 || contentHeight <= 0) return
        val w = contentWidth.toFloat()
        val h = contentHeight.toFloat()

        val m = Matrix()
        m.postScale(w / viewW, h / viewH)  // undo the stretch: back to frame pixels
        m.postTranslate(-w / 2f, -h / 2f)  // centre the frame on the origin
        orientation.applyTo(m)             // rotate / mirror / flip
        val (shownW, shownH) = if (orientation.swapsSides) h to w else w to h
        val scale = minOf(viewW / shownW, viewH / shownH) // fit inside the view (letterbox)
        m.postScale(scale, scale)
        m.postTranslate(viewW / 2f, viewH / 2f)
        setTransform(m)
    }
}
