package io.github.chrishad95.endoscopeviewer.capture

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.SystemClock
import androidx.core.graphics.scale
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.chrishad95.endoscopeviewer.R
import io.github.chrishad95.endoscopeviewer.camera.CameraManager
import io.github.chrishad95.endoscopeviewer.camera.VideoFormat
import io.github.chrishad95.endoscopeviewer.record.VideoRecorder
import io.github.chrishad95.endoscopeviewer.ui.ImageOrientation
import io.github.chrishad95.endoscopeviewer.util.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/**
 * Takes photos, records videos, and remembers the last saved file for the thumbnail.
 * Lives across activity re-creation.
 */
class CaptureViewModel(app: Application) : AndroidViewModel(app) {

    /** The last photo or video saved, shown as the thumbnail. */
    data class Media(val uri: Uri, val mimeType: String, val thumbnail: Bitmap?)

    /** A recording in progress; [startedAt] is in SystemClock.elapsedRealtime() milliseconds. */
    data class Recording(val startedAt: Long)

    private val files = MediaFiles(app)

    private val _lastMedia = MutableStateFlow<Media?>(null)
    val lastMedia: StateFlow<Media?> = _lastMedia.asStateFlow()

    private val _recording = MutableStateFlow<Recording?>(null)
    val recording: StateFlow<Recording?> = _recording.asStateFlow()

    /** Messages to show once (buffered while the screen is in the background). */
    private val _errors = Channel<String>(Channel.BUFFERED)
    val errors: Flow<String> = _errors.receiveAsFlow()

    private var photoBusy = false

    // The recording in progress. Main thread only.
    private var recordingBusy = false // starting or stopping
    private var recorder: VideoRecorder? = null
    private var pendingVideo: MediaFiles.Pending? = null
    private var recordingCamera: CameraManager? = null

    // ------------------------------------------------------------------ photos

    /**
     * Takes a photo, turns it like the preview ([orientation]), encodes it at [jpegQuality] and
     * saves it. Returns false (and does nothing) if the previous photo is still being taken.
     */
    fun capture(camera: CameraManager, orientation: ImageOrientation, jpegQuality: Int, thumbnailSizePx: Int): Boolean {
        if (photoBusy) return false
        photoBusy = true
        viewModelScope.launch {
            try {
                val raw = camera.capturePhoto()
                val (jpeg, thumb) = withContext(Dispatchers.Default) { process(raw, orientation, jpegQuality, thumbnailSizePx) }
                val uri = files.savePhoto(jpeg)
                AppLog.d("Capture: saved ${jpeg.size} bytes to $uri")
                _lastMedia.value = Media(uri, "image/jpeg", thumb)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w("Capture failed: ${e.javaClass.simpleName}: ${e.message}")
                _errors.trySend(message(R.string.photo_save_failed, e))
            } finally {
                photoBusy = false
            }
        }
        return true
    }

    // ------------------------------------------------------------------ video (FR-5)

    /** Starts recording [format] frames from [camera], turned like the preview. */
    fun startRecording(camera: CameraManager, format: VideoFormat, orientation: ImageOrientation) {
        if (recordingBusy || recorder != null) return
        recordingBusy = true
        viewModelScope.launch {
            var pending: MediaFiles.Pending? = null
            var rec: VideoRecorder? = null
            try {
                pending = files.createVideo()
                rec = VideoRecorder(format, orientation)
                rec.start(pending.fileDescriptor)
                camera.addRecordingSurface(rec.inputSurface)
                recorder = rec
                pendingVideo = pending
                recordingCamera = camera
                _recording.value = Recording(SystemClock.elapsedRealtime())
                AppLog.d("Video: recording ${rec.outputWidth}x${rec.outputHeight} at ${format.fps} fps")
            } catch (e: Exception) {
                withContext(NonCancellable) {
                    // stop() frees the encoder; its own error (e.g. "no frames") doesn't matter here.
                    rec?.let { runCatching { it.stop() } }
                    pending?.let { files.discard(it) }
                }
                if (e is CancellationException) throw e
                AppLog.w("Video: start failed: ${e.javaClass.simpleName}: ${e.message}")
                _errors.trySend(message(R.string.video_start_failed, e))
            } finally {
                recordingBusy = false
            }
        }
    }

    /**
     * Stops recording and saves the file. Safe to call when not recording. MainActivity calls it
     * from onStop, which always runs before this ViewModel is cleared; finishing the file then
     * continues even if the screen goes away.
     */
    fun stopRecording() {
        val rec = recorder ?: return
        val pending = pendingVideo ?: return
        val camera = recordingCamera
        recorder = null
        pendingVideo = null
        recordingCamera = null
        _recording.value = null
        recordingBusy = true

        camera?.removeRecordingSurface(rec.inputSurface)
        viewModelScope.launch {
            withContext(NonCancellable) {
                try {
                    val frames = rec.stop()
                    val uri = files.publishVideo(pending)
                    AppLog.d("Video: saved $frames frames to $uri")
                    val thumb = withContext(Dispatchers.IO) { videoThumbnail(uri) }
                    _lastMedia.value = Media(uri, "video/mp4", thumb)
                } catch (e: Exception) {
                    AppLog.w("Video: save failed: ${e.javaClass.simpleName}: ${e.message}")
                    files.discard(pending)
                    _errors.trySend(message(R.string.video_save_failed, e))
                } finally {
                    recordingBusy = false
                }
            }
        }
    }

    /** Hides the thumbnail if the user deleted that file while we were away. */
    fun checkLastMediaStillExists() {
        val media = _lastMedia.value ?: return
        viewModelScope.launch {
            if (!files.exists(media.uri) && _lastMedia.value == media) _lastMedia.value = null
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun message(resId: Int, e: Exception) =
        getApplication<Application>().getString(resId, e.message ?: e.javaClass.simpleName)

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
        return jpeg to shrink(photo, thumbSizePx)
    }

    /** First frame of the saved video, for the thumbnail. */
    private fun videoThumbnail(uri: Uri): Bitmap? = try {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(getApplication(), uri)
            retriever.getFrameAtTime(0)?.let { shrink(it, thumbnailSizePx()) }
        } finally {
            retriever.release()
        }
    } catch (e: Exception) {
        null // a missing thumbnail is not worth an error
    }

    private fun thumbnailSizePx() = getApplication<Application>().resources.getDimensionPixelSize(R.dimen.thumbnail_size)

    /** Scales [bitmap] down so its short side is [sizePx]; recycles the original if it made a copy. */
    private fun shrink(bitmap: Bitmap, sizePx: Int): Bitmap {
        val scale = sizePx.toFloat() / minOf(bitmap.width, bitmap.height)
        if (scale >= 1f) return bitmap
        return bitmap.scale((bitmap.width * scale).toInt().coerceAtLeast(1), (bitmap.height * scale).toInt().coerceAtLeast(1))
            .also { if (it !== bitmap) bitmap.recycle() }
    }
}
