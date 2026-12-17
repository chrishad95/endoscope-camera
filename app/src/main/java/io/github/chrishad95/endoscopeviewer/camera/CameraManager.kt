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

    /** Live video is running. */
    data class Previewing(val width: Int, val height: Int, val fps: Int) : CameraState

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

    /** Start watching for cameras and open the first one found. Call from onStart. */
    fun start()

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
}

class CaptureException(message: String, cause: Throwable? = null) : Exception(message, cause)
