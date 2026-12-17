package io.github.chrishad95.endoscopeviewer.ui

import android.graphics.Matrix

/**
 * How to turn the camera picture before showing or saving it. Endoscope images often come out
 * rotated or mirrored, so the user can fix both (FR-2). The same transform is applied to the
 * preview and to saved photos, so a photo always looks like the screen did.
 *
 * Order: rotate clockwise by [rotation], then mirror left-right and/or flip upside-down as seen
 * on screen.
 */
data class ImageOrientation(
    val rotation: Int = 0,
    val mirror: Boolean = false,
    val flip: Boolean = false,
) {
    /** True when width and height swap places (90° or 270°). */
    val swapsSides: Boolean get() = rotation % 180 != 0

    fun rotatedClockwise() = copy(rotation = (rotation + 90) % 360)

    /** Adds this transform to [m], around the origin (callers centre the image first). */
    fun applyTo(m: Matrix) {
        m.postRotate(rotation.toFloat())
        m.postScale(if (mirror) -1f else 1f, if (flip) -1f else 1f)
    }

    val isIdentity: Boolean get() = rotation == 0 && !mirror && !flip
}
