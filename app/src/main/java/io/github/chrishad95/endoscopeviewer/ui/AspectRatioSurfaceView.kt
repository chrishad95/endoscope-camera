package io.github.chrishad95.endoscopeviewer.ui

import android.content.Context
import android.util.AttributeSet
import android.view.SurfaceView
import kotlin.math.roundToInt

/**
 * A SurfaceView that keeps the camera's aspect ratio and fits inside the space it is given
 * (black bars instead of a stretched picture). Center it in its parent with layout_gravity.
 */
class AspectRatioSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : SurfaceView(context, attrs) {

    /** width / height; 0 means "fill the parent". */
    private var ratio = 0f

    fun setAspectRatio(width: Int, height: Int) {
        val r = if (width > 0 && height > 0) width.toFloat() / height else 0f
        if (r != ratio) {
            ratio = r
            requestLayout()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        if (ratio <= 0f || width == 0 || height == 0) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        if (width < height * ratio) {
            setMeasuredDimension(width, (width / ratio).roundToInt())
        } else {
            setMeasuredDimension((height * ratio).roundToInt(), height)
        }
    }
}
