package io.github.chrishad95.endoscopeviewer.camera

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.view.Surface
import io.github.chrishad95.endoscopeviewer.util.AppLog
import io.github.chrishad95.endoscopeviewer.util.Hex
import com.herohan.uvcapp.CameraException
import com.herohan.uvcapp.CameraHelper
import com.herohan.uvcapp.ICameraHelper
import com.herohan.uvcapp.IImageCapture
import com.serenegiant.usb.Size
import com.serenegiant.usb.UVCCamera
import com.serenegiant.utils.UVCUtils
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * [CameraManager] built on the UVCAndroid library (com.herohan:UVCAndroid).
 *
 * The library does the USB and video work on its own background thread and reports progress
 * through [ICameraHelper.StateCallback] on the main thread, in this order:
 *   onAttach -> (we call selectDevice; the library asks for USB permission if needed)
 *   onDeviceOpen -> (we call openCamera) -> onCameraOpen -> (we start the preview)
 * and on unplug: onCameraClose -> onDeviceClose -> onDetach.
 * A camera that is already plugged in is also reported through onAttach (the library polls).
 */
class UvcCameraManager(context: Context) : CameraManager {

    private val appContext = context.applicationContext
    private val usbManager = appContext.getSystemService(UsbManager::class.java)

    private val _state = MutableStateFlow<CameraState>(CameraState.NoCamera)
    override val state: StateFlow<CameraState> = _state.asStateFlow()

    private var helper: ICameraHelper? = null
    private var device: UsbDevice? = null
    private var cameraOpen = false
    private var surface: Surface? = null
    private var surfaceAdded = false

    init {
        // The library otherwise finds the Application object by reflection.
        UVCUtils.init(appContext)
    }

    override fun start() {
        if (helper != null) return
        AppLog.d("Camera: start watching for USB cameras")
        _state.value = CameraState.NoCamera
        val h = CameraHelper()
        h.setStateCallback(Callback(h))
        // FR-4: JPG quality about 95. The config is handed to the camera when it opens.
        h.imageCaptureConfig = h.imageCaptureConfig.setJpegCompressionQuality(JPEG_QUALITY)
        helper = h
    }

    override fun stop() {
        val h = helper ?: return
        AppLog.d("Camera: stop (releasing camera)")
        helper = null
        device = null
        cameraOpen = false
        surfaceAdded = false
        // release() closes the camera asynchronously on the library's thread; no callbacks follow.
        h.release()
        _state.value = CameraState.NoCamera
    }

    override fun retry() {
        stop()
        start()
    }

    override fun retryPermission() {
        val h = helper ?: return
        val d = device ?: return
        _state.value = CameraState.Connecting(describe(d))
        h.selectDevice(d)
    }

    override fun setPreviewSurface(surface: Surface?) {
        val h = helper
        if (surface == null) {
            val old = this.surface
            if (old != null && surfaceAdded) h?.removeSurface(old)
            this.surface = null
            surfaceAdded = false
            return
        }
        this.surface = surface
        surfaceAdded = false
        attachSurfaceIfReady()
    }

    /**
     * The library reads the frame back from its OpenGL renderer (at the stream size, i.e. the
     * resolution we chose in onCameraOpen), encodes it as JPEG on its own thread, and writes it
     * to the OutputStream we give it. We keep the bytes in memory and let the caller save them,
     * so the file name, folder and error handling stay in our code.
     */
    override suspend fun capturePhoto(): ByteArray {
        val h = helper
        if (h == null || !cameraOpen) throw CaptureException("The camera isn't running.")
        return suspendCancellableCoroutine { cont ->
            val out = ByteArrayOutputStream()
            val options = IImageCapture.OutputFileOptions.Builder(out).build()
            // The callbacks can arrive on the main thread or a library thread; resuming is thread-safe.
            h.takePicture(options, object : IImageCapture.OnImageCaptureCallback {
                override fun onImageSaved(results: IImageCapture.OutputFileResults) {
                    val bytes = out.toByteArray()
                    if (!cont.isActive) return
                    if (bytes.isEmpty()) {
                        cont.resumeWithException(CaptureException("The camera returned an empty picture."))
                    } else {
                        cont.resume(bytes)
                    }
                }

                override fun onError(imageCaptureError: Int, message: String, cause: Throwable?) {
                    if (cont.isActive) cont.resumeWithException(CaptureException("$message (code $imageCaptureError)", cause))
                }
            })
        }
    }

    private fun attachSurfaceIfReady() {
        val h = helper ?: return
        val s = surface ?: return
        if (cameraOpen && !surfaceAdded) {
            h.addSurface(s, false)
            surfaceAdded = true
        }
    }

    /**
     * Callbacks for one helper instance. Callbacks are posted to the main thread, so one can
     * arrive after stop() or retry() replaced the helper; those are ignored.
     */
    private inner class Callback(private val owner: ICameraHelper) : ICameraHelper.StateCallback {
        private val current get() = helper === owner

        override fun onAttach(d: UsbDevice) {
            if (!current) return
            AppLog.d("Camera: attached ${describe(d)}")
            if (device != null) return // already using a camera; ignore any second one
            device = d
            _state.value = CameraState.Connecting(describe(d))
            helper?.selectDevice(d) // asks for USB permission if we don't have it yet
        }

        override fun onDeviceOpen(d: UsbDevice, isFirstOpen: Boolean) {
            if (!current) return
            AppLog.d("Camera: USB device opened, opening camera")
            helper?.openCamera()
        }

        override fun onCameraOpen(d: UsbDevice) {
            if (!current) return
            val h = owner
            val sizes = h.supportedSizeList.orEmpty()
            AppLog.d("Camera: open. Supported sizes: " + sizes.joinToString { "${typeName(it.type)} ${it.width}x${it.height}@${it.fps}" })

            // FR-2: highest resolution by default (settings to choose another come in Milestone 4).
            val best = chooseDefaultSize(sizes)
            if (best != null) h.previewSize = best
            h.startPreview()
            cameraOpen = true
            attachSurfaceIfReady()

            val size = best ?: h.previewSize
            if (size != null) {
                AppLog.d("Camera: previewing ${typeName(size.type)} ${size.width}x${size.height}@${size.fps}")
                _state.value = CameraState.Previewing(size.width, size.height, size.fps)
            } else {
                _state.value = CameraState.Previewing(UVCCamera.DEFAULT_PREVIEW_WIDTH, UVCCamera.DEFAULT_PREVIEW_HEIGHT, UVCCamera.DEFAULT_PREVIEW_FPS)
            }
        }

        override fun onCameraClose(d: UsbDevice) {
            if (!current) return
            AppLog.d("Camera: closed")
            surface?.let { if (surfaceAdded) helper?.removeSurface(it) }
            cameraOpen = false
            surfaceAdded = false
            // When the cable was pulled, onDetach follows and shows the waiting screen. If the
            // device is still plugged in, the camera closed for some other reason.
            if (usbManager.deviceList.values.any { it.deviceName == d.deviceName }) {
                _state.value = CameraState.Failed(describe(d), "The camera stopped unexpectedly.")
            } else {
                _state.value = CameraState.NoCamera
            }
        }

        override fun onDeviceClose(d: UsbDevice) {
            AppLog.d("Camera: USB device closed")
        }

        override fun onDetach(d: UsbDevice) {
            if (!current) return
            AppLog.d("Camera: detached ${describe(d)}")
            if (d.deviceName == device?.deviceName) {
                device = null
                cameraOpen = false
                surfaceAdded = false
                _state.value = CameraState.NoCamera
            }
        }

        override fun onCancel(d: UsbDevice) {
            if (!current) return
            AppLog.w("Camera: USB permission denied for ${describe(d)}")
            _state.value = CameraState.PermissionDenied(describe(d))
        }

        override fun onError(d: UsbDevice, e: CameraException) {
            // Overrides the library's default, which only shows a toast.
            if (!current) return
            AppLog.w("Camera: error ${e.code}: ${e.message}")
            cameraOpen = false
            _state.value = CameraState.Failed(describe(d), "${e.message ?: "Unknown error"} (code ${e.code})")
        }
    }

    /** Largest MJPEG size (MJPEG is what reaches 30 fps over USB 2.0), then the highest frame rate. */
    private fun chooseDefaultSize(sizes: List<Size>): Size? {
        val mjpeg = sizes.filter { it.type == UVCCamera.UVC_VS_FRAME_MJPEG }
        val candidates = mjpeg.ifEmpty { sizes }
        return candidates.maxWithOrNull(compareBy<Size>({ it.width * it.height }, { it.fps }))
    }

    private fun typeName(type: Int) = when (type) {
        UVCCamera.UVC_VS_FRAME_MJPEG -> "MJPEG"
        UVCCamera.UVC_VS_FRAME_UNCOMPRESSED -> "YUV"
        else -> "type$type"
    }

    private fun describe(d: UsbDevice): String {
        val name = runCatching { d.productName }.getOrNull()?.takeIf { it.isNotBlank() } ?: "USB camera"
        return "$name (${Hex.word(d.vendorId).removePrefix("0x")}:${Hex.word(d.productId).removePrefix("0x")})"
    }

    private companion object {
        const val JPEG_QUALITY = 95
    }
}
