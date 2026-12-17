package io.github.chrishad95.endoscopeviewer.capture

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.chrishad95.endoscopeviewer.camera.CameraManager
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

    /** Returns false (and does nothing) if the previous photo is still being taken. */
    fun capture(camera: CameraManager, thumbnailSizePx: Int): Boolean {
        if (busy) return false
        busy = true
        viewModelScope.launch {
            try {
                val jpeg = camera.capturePhoto()
                val uri = store.save(jpeg)
                AppLog.d("Capture: saved ${jpeg.size} bytes to $uri")
                val thumb = withContext(Dispatchers.Default) { decodeThumbnail(jpeg, thumbnailSizePx) }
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

    /** Decodes a small version of the JPEG (power-of-two downscale) for the thumbnail. */
    private fun decodeThumbnail(jpeg: ByteArray, sizePx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= sizePx && bounds.outHeight / (sample * 2) >= sizePx) sample *= 2
        return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }
}
