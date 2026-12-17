package io.github.chrishad95.endoscopeviewer.capture

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.core.graphics.scale
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.chrishad95.endoscopeviewer.camera.CameraManager
import io.github.chrishad95.endoscopeviewer.ui.ImageOrientation
import io.github.chrishad95.endoscopeviewer.util.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/** Takes photos and remembers the last one for the thumbnail. Lives across activity re-creation. */
class CaptureViewModel(app: Application) : AndroidViewModel(app) {

    data class Photo(val uri: Uri, val thumbnail: Bitmap?)

    private val store = PhotoStore(app)

    private val _lastPhoto = MutableStateFlow<Photo?>(null)
    val lastPhoto: StateFlow<Photo?> = _lastPhoto.asStateFlow()

    /** Error messages to show once (buffered while the screen is in the background). */
    private val _errors = Channel<String>(Channel.BUFFERED)
    val errors: Flow<String> = _errors.receiveAsFlow()

    private var busy = false

    /**
     * Takes a photo, turns it like the preview ([orientation]), encodes it at [jpegQuality] and
     * saves it. Returns false (and does nothing) if the previous photo is still being taken.
     */
    fun capture(camera: CameraManager, orientation: ImageOrientation, jpegQuality: Int, thumbnailSizePx: Int): Boolean {
        if (busy) return false
        busy = true
        viewModelScope.launch {
            try {
                val raw = camera.capturePhoto()
                val (jpeg, thumb) = withContext(Dispatchers.Default) { process(raw, orientation, jpegQuality, thumbnailSizePx) }
                val uri = store.save(jpeg)
                AppLog.d("Capture: saved ${jpeg.size} bytes to $uri")
                _lastPhoto.value = Photo(uri, thumb)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w("Capture failed: ${e.javaClass.simpleName}: ${e.message}")
                _errors.trySend(e.message ?: e.javaClass.simpleName)
            } finally {
                busy = false
            }
        }
        return true
    }

    /** Hides the thumbnail if the user deleted that photo while we were away. */
    fun checkLastPhotoStillExists() {
        val photo = _lastPhoto.value ?: return
        viewModelScope.launch {
            if (!store.exists(photo.uri) && _lastPhoto.value == photo) _lastPhoto.value = null
        }
    }

    /**
     * The camera layer hands over a maximum-quality JPEG. Decode it, apply the rotation / mirror
     * / flip, and encode once at the user's quality, so the photo is compressed only once at
     * that setting. Also returns a small thumbnail.
     */
    private fun process(raw: ByteArray, orientation: ImageOrientation, quality: Int, thumbSizePx: Int): Pair<ByteArray, Bitmap?> {
        val decoded = BitmapFactory.decodeByteArray(raw, 0, raw.size)
            ?: throw IllegalStateException("The camera returned an unreadable picture.")
        val photo = if (orientation.isIdentity) decoded else {
            val m = Matrix().also(orientation::applyTo)
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true).also { decoded.recycle() }
        }
        val jpeg = ByteArrayOutputStream().use { out ->
            photo.compress(Bitmap.CompressFormat.JPEG, quality, out)
            out.toByteArray()
        }
        val scale = thumbSizePx.toFloat() / minOf(photo.width, photo.height)
        val thumb = if (scale < 1f) {
            photo.scale((photo.width * scale).toInt().coerceAtLeast(1), (photo.height * scale).toInt().coerceAtLeast(1))
                .also { photo.recycle() }
        } else photo
        return jpeg to thumb
    }
}
