package io.github.chrishad95.endoscopeviewer.camera

import android.view.Surface
import kotlinx.coroutines.flow.StateFlow

/** What the preview screen should show. */
sealed interface CameraState {
    /** No USB camera attached: show the "Connect your endoscope" screen. */
    data object NoCamera : CameraState

    /** A camera is attached and is being opened (USB permission may be on screen). */
    data class Connecting(val deviceName: String) : CameraState

    /** The user refused USB access to the camera. */
    data class PermissionDenied(val deviceName: String) : CameraState

    /** Live video is running in [format]; [supported] is everything the camera offers. */
    data class Previewing(val format: VideoFormat, val supported: List<VideoFormat>) : CameraState

    /** Opening or running the camera failed. */
    data class Failed(val deviceName: String, val message: String) : CameraState
}

/**
 * The app's only view of the camera. Everything specific to the UVC library lives in the
 * implementation (see [UvcCameraManager]), so the library can be swapped later.
 *
 * All methods must be called on the main thread.
 */
interface CameraManager {
    val state: StateFlow<CameraState>

    /**
     * Start watching for cameras and open the first one found. Call from onStart.
     * [preferred] is used if the camera supports it; otherwise (or if null) the highest
     * resolution is chosen.
     */
    fun start(preferred: VideoFormat?)

    /** Close the camera and stop watching. Call from onStop. */
    fun stop()

    /** Start over after a failure (closes everything, then starts again). */
    fun retry()

    /** Ask for USB permission again after the user refused it. */
    fun retryPermission()

    /** The surface to draw the preview on, or null when it is destroyed. */
    fun setPreviewSurface(surface: Surface?)

    /**
     * Grabs the current frame at the stream resolution and returns it as JPEG bytes.
     * Only works while [state] is [CameraState.Previewing]; throws [CaptureException] otherwise
     * or when the capture fails.
     */
    suspend fun capturePhoto(): ByteArray

    /**
     * Also draw every frame into [surface] (used by the video recorder). Only works while
     * previewing; throws [CaptureException] otherwise. The camera forgets the surface when it
     * closes.
     */
    fun addRecordingSurface(surface: Surface)

    /** Stop drawing into a surface given to [addRecordingSurface]. */
    fun removeRecordingSurface(surface: Surface)
}

/** One resolution / frame rate / encoding the camera can stream. */
data class VideoFormat(val width: Int, val height: Int, val fps: Int, val mjpeg: Boolean) {
    /** Stable text form, used to store the choice in settings, e.g. "MJPEG:1280x1024@30". */
    val key: String get() = "${if (mjpeg) "MJPEG" else "YUV"}:${width}x$height@$fps"

    companion object {
        private val KEY = Regex("""(MJPEG|YUV):(\d+)x(\d+)@(\d+)""")

        fun fromKey(key: String?): VideoFormat? {
            val m = KEY.matchEntire(key ?: return null) ?: return null
            val (enc, w, h, fps) = m.destructured
            return VideoFormat(w.toInt(), h.toInt(), fps.toInt(), enc == "MJPEG")
        }

        /** Best first: larger picture, then higher frame rate, then MJPEG (smoother over USB 2.0). */
        val BEST_FIRST: Comparator<VideoFormat> =
            compareByDescending<VideoFormat> { it.width * it.height }.thenByDescending { it.fps }.thenByDescending { it.mjpeg }
    }
}

class CaptureException(message: String, cause: Throwable? = null) : Exception(message, cause)
