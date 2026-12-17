package io.github.chrishad95.endoscopeviewer

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.media.MediaActionSound
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.format.DateUtils
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.github.chrishad95.endoscopeviewer.camera.CameraManager
import io.github.chrishad95.endoscopeviewer.camera.CameraState
import io.github.chrishad95.endoscopeviewer.camera.UvcCameraManager
import io.github.chrishad95.endoscopeviewer.capture.CaptureViewModel
import io.github.chrishad95.endoscopeviewer.debug.DebugActivity
import io.github.chrishad95.endoscopeviewer.settings.AppSettings
import io.github.chrishad95.endoscopeviewer.settings.SettingsActivity
import io.github.chrishad95.endoscopeviewer.ui.ImageOrientation
import io.github.chrishad95.endoscopeviewer.ui.PreviewView
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The live preview screen: live picture (Milestone 1), photo capture (Milestone 2) and the
 * settings and on-screen controls of Milestone 4.
 *
 * Lifecycle, per the spec:
 *  - onStart: read the settings, then start watching for the camera; it opens as soon as it is
 *    attached and permitted.
 *  - onStop (background, screen off, Settings on top): release the camera. Returning from
 *    Settings therefore reopens the camera with the new resolution.
 *  - Rotation is handled as a configuration change (see the manifest), so turning the phone only
 *    resizes the preview instead of closing and reopening the camera.
 *  - Unplug returns to the waiting screen; plugging back in reconnects without a restart.
 *
 * Photos: the shutter button or either volume key saves a JPG (see [CaptureViewModel]).
 * Video (Milestone 5): the record button starts and stops an MP4 recording; leaving the screen,
 * unplugging the camera or opening Settings stops and saves it. The thumbnail opens the last
 * photo or video in the gallery.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var camera: CameraManager
    private val captureModel: CaptureViewModel by viewModels()

    private lateinit var preview: PreviewView
    private lateinit var statusPanel: View
    private lateinit var statusProgress: ProgressBar
    private lateinit var statusTitle: TextView
    private lateinit var statusMessage: TextView
    private lateinit var statusAction: Button
    private lateinit var statusSecondary: Button
    private lateinit var captureBar: View
    private lateinit var orientationBar: View
    private lateinit var settingsButton: View
    private lateinit var thumbnail: ImageView
    private lateinit var recordButton: ImageButton
    private lateinit var recordingIndicator: TextView
    private lateinit var flash: View

    /** The system camera sounds; loaded once so they play without delay. */
    private val shutterSound = MediaActionSound()

    /** Rotation / mirror / flip, from Settings or the quick buttons. Applied to preview and photos. */
    private var orientation = ImageOrientation()

    /** Surface wrapping the TextureView's SurfaceTexture, handed to the camera. */
    private var previewSurface: Surface? = null

    /** Volume key presses we used as a shutter, so their key-up doesn't reach the system either. */
    private var consumedKeyDown = false

    /** Android only lets apps open USB video devices while they hold the CAMERA permission. */
    private var cameraPermissionDenied = false

    // Auto-hide of the on-screen controls (Milestone 4).
    private var autoHide = true
    private var controlsShown = true
    private var wasPreviewing = false
    private val hideControlsRunnable = Runnable { setControlsShown(false) }

    private val cameraPermissionRequest = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        cameraPermissionDenied = !granted
        if (granted) startCamera() else render(camera.state.value)
    }

    /** What to do once storage permission is granted (Android 8–9 only, see MediaFiles). */
    private var afterStoragePermission: (() -> Unit)? = null

    private val storagePermissionRequest = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val action = afterStoragePermission
        afterStoragePermission = null
        if (granted) action?.invoke() else Toast.makeText(this, R.string.storage_permission_needed, Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)

        camera = UvcCameraManager(this)
        shutterSound.load(MediaActionSound.SHUTTER_CLICK)
        shutterSound.load(MediaActionSound.START_VIDEO_RECORDING)
        shutterSound.load(MediaActionSound.STOP_VIDEO_RECORDING)

        preview = findViewById(R.id.preview)
        statusPanel = findViewById(R.id.statusPanel)
        statusProgress = findViewById(R.id.statusProgress)
        statusTitle = findViewById(R.id.statusTitle)
        statusMessage = findViewById(R.id.statusMessage)
        statusAction = findViewById(R.id.statusAction)
        statusSecondary = findViewById(R.id.statusSecondary)
        captureBar = findViewById(R.id.captureBar)
        orientationBar = findViewById(R.id.orientationBar)
        settingsButton = findViewById(R.id.settingsButton)
        thumbnail = findViewById(R.id.thumbnail)
        recordButton = findViewById(R.id.recordButton)
        recordingIndicator = findViewById(R.id.recordingIndicator)
        flash = findViewById(R.id.flash)

        // The preview runs edge to edge; keep the buttons and the status text clear of the
        // status bar, navigation bar and camera cutout.
        val margin = resources.getDimensionPixelSize(R.dimen.overlay_margin)
        val barPadding = captureBar.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            settingsButton.updateLayoutParams<FrameLayout.LayoutParams> {
                topMargin = margin + bars.top
                rightMargin = margin + bars.right
            }
            orientationBar.updateLayoutParams<FrameLayout.LayoutParams> {
                topMargin = margin + bars.top
                leftMargin = margin + bars.left
            }
            recordingIndicator.updateLayoutParams<FrameLayout.LayoutParams> { topMargin = margin + bars.top }
            statusPanel.updatePadding(top = bars.top, bottom = bars.bottom)
            captureBar.updatePadding(
                left = barPadding + bars.left,
                right = barPadding + bars.right,
                bottom = barPadding + bars.bottom,
            )
            insets
        }

        preview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                val s = Surface(texture)
                previewSurface = s
                camera.setPreviewSurface(s)
            }

            override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                camera.setPreviewSurface(null)
                previewSurface?.release()
                previewSurface = null
                return true // the view releases the SurfaceTexture
            }

            override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit
            override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
        }

        preview.setOnClickListener { if (camera.state.value is CameraState.Previewing) setControlsShown(!controlsShown) }
        settingsButton.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        findViewById<View>(R.id.shutterButton).setOnClickListener { takePhoto() }
        findViewById<View>(R.id.rotateButton).setOnClickListener { changeOrientation(orientation.rotatedClockwise()) }
        findViewById<View>(R.id.mirrorButton).setOnClickListener { changeOrientation(orientation.copy(mirror = !orientation.mirror)) }
        thumbnail.setOnClickListener { openLastMedia() }
        recordButton.setOnClickListener { toggleRecording() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { camera.state.collect(::render) }
                launch {
                    captureModel.lastMedia.collect { media ->
                        thumbnail.visibility = if (media == null) View.GONE else View.VISIBLE
                        if (media?.thumbnail != null) thumbnail.setImageBitmap(media.thumbnail) else thumbnail.setImageDrawable(null)
                        thumbnail.contentDescription = getString(
                            if (media?.mimeType?.startsWith("video/") == true) R.string.action_open_last_video else R.string.action_open_last_photo,
                        )
                    }
                }
                launch { captureModel.recording.collect(::renderRecording) }
                launch {
                    captureModel.errors.collect { message ->
                        Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // Settings may have changed while we were in the background.
        orientation = AppSettings.orientation(this)
        preview.setOrientation(orientation)
        autoHide = AppSettings.autoHideControls(this)
        captureModel.checkLastMediaStillExists()

        if (hasCameraPermission()) {
            cameraPermissionDenied = false
            startCamera()
        } else if (!cameraPermissionDenied) {
            cameraPermissionRequest.launch(Manifest.permission.CAMERA)
        } else {
            render(camera.state.value)
        }
    }

    override fun onStop() {
        super.onStop()
        // Save any recording before the camera goes away.
        captureModel.stopRecording()
        camera.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
        preview.removeCallbacks(hideControlsRunnable)
        shutterSound.release()
    }

    private fun startCamera() = camera.start(AppSettings.preferredFormat(this))

    private fun hasCameraPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun changeOrientation(value: ImageOrientation) {
        orientation = value
        AppSettings.saveOrientation(this, value)
        preview.setOrientation(value)
    }

    // ------------------------------------------------------------------ on-screen controls

    /** Any touch while the controls are up restarts the auto-hide countdown. */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && controlsShown) scheduleHide()
        return super.dispatchTouchEvent(ev)
    }

    /** Fades the buttons in or out. Only used while previewing; other screens always show Settings. */
    private fun setControlsShown(shown: Boolean) {
        controlsShown = shown
        preview.removeCallbacks(hideControlsRunnable)
        // Rotation is fixed while recording (the video size is set when it starts).
        val recording = captureModel.recording.value != null
        orientationBar.visibility = if (recording) View.GONE else orientationBar.visibility
        for (v in listOfNotNull(captureBar, orientationBar.takeUnless { recording }, settingsButton)) {
            v.animate().cancel()
            if (shown) {
                v.visibility = View.VISIBLE
                v.animate().alpha(1f).setDuration(FADE_MS).start()
            } else {
                // INVISIBLE (not just transparent) so hidden buttons can't be tapped by accident.
                v.animate().alpha(0f).setDuration(FADE_MS).withEndAction { v.visibility = View.INVISIBLE }.start()
            }
        }
        if (shown) scheduleHide()
    }

    private fun scheduleHide() {
        preview.removeCallbacks(hideControlsRunnable)
        if (autoHide && camera.state.value is CameraState.Previewing) preview.postDelayed(hideControlsRunnable, AUTO_HIDE_MS)
    }

    // ------------------------------------------------------------------ photos

    private val canTakePhoto get() = camera.state.value is CameraState.Previewing && statusPanel.visibility != View.VISIBLE

    /** On Android 8–9, asks for storage permission first and runs [action] once granted. */
    private fun needsStoragePermission(action: () -> Unit): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        ) return false
        afterStoragePermission = action
        storagePermissionRequest.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        return true
    }

    private fun takePhoto() {
        if (!canTakePhoto) return
        if (needsStoragePermission(::takePhoto)) return
        val started = captureModel.capture(
            camera,
            orientation,
            AppSettings.jpegQuality(this),
            resources.getDimensionPixelSize(R.dimen.thumbnail_size),
        )
        if (started) {
            if (AppSettings.shutterSoundEnabled(this)) shutterSound.play(MediaActionSound.SHUTTER_CLICK)
            showFlash()
        }
    }

    /** Brief white flash over the preview as photo feedback (FR-4). */
    private fun showFlash() {
        flash.animate().cancel()
        flash.alpha = 0.8f
        flash.visibility = View.VISIBLE
        flash.animate().alpha(0f).setDuration(250).withEndAction { flash.visibility = View.GONE }.start()
    }

    private fun openLastMedia() {
        val media = captureModel.lastMedia.value ?: return
        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(media.uri, media.mimeType)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(view)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.no_gallery_app, Toast.LENGTH_SHORT).show()
        }
    }

    // ------------------------------------------------------------------ video

    private fun toggleRecording() {
        if (captureModel.recording.value != null) {
            captureModel.stopRecording()
            if (AppSettings.shutterSoundEnabled(this)) shutterSound.play(MediaActionSound.STOP_VIDEO_RECORDING)
            return
        }
        val state = camera.state.value as? CameraState.Previewing ?: return
        if (needsStoragePermission(::toggleRecording)) return
        if (AppSettings.shutterSoundEnabled(this)) shutterSound.play(MediaActionSound.START_VIDEO_RECORDING)
        captureModel.startRecording(camera, state.format, orientation)
    }

    /** Record button look, the red time indicator, and hiding the rotate/mirror buttons. */
    private fun renderRecording(recording: CaptureViewModel.Recording?) {
        recordButton.isActivated = recording != null
        recordButton.contentDescription = getString(if (recording != null) R.string.action_record_stop else R.string.action_record_start)
        recordingIndicator.visibility = if (recording != null) View.VISIBLE else View.GONE
        if (recording != null) {
            orientationBar.visibility = View.GONE
            lifecycleScope.launch {
                // Update the elapsed time until this recording ends.
                while (captureModel.recording.value === recording) {
                    val seconds = (SystemClock.elapsedRealtime() - recording.startedAt) / 1000
                    recordingIndicator.text = DateUtils.formatElapsedTime(seconds)
                    delay(250)
                }
            }
        } else if (camera.state.value is CameraState.Previewing && controlsShown) {
            orientationBar.animate().cancel()
            orientationBar.alpha = 1f
            orientationBar.visibility = View.VISIBLE
        }
    }

    /** Either volume key (or a hardware camera key) takes a photo while the picture is showing. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (isShutterKey(keyCode) && canTakePhoto) {
            if (event.repeatCount == 0) takePhoto() // holding the key doesn't fire a burst
            consumedKeyDown = true
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (isShutterKey(keyCode) && consumedKeyDown) {
            consumedKeyDown = false
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun isShutterKey(keyCode: Int) =
        keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_CAMERA

    // ------------------------------------------------------------------ rendering

    private fun render(state: CameraState) {
        val previewing = state is CameraState.Previewing && !(cameraPermissionDenied && !hasCameraPermission())

        // Keep the screen awake while there is a picture to look at, if the setting allows.
        if (previewing && AppSettings.keepScreenOn(this)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        if (!previewing) {
            // The camera is gone (unplugged, failed, or stopped): save any recording.
            captureModel.stopRecording()
            // Waiting / error screens: no photo buttons, Settings always reachable.
            wasPreviewing = false
            preview.removeCallbacks(hideControlsRunnable)
            controlsShown = true
            captureBar.visibility = View.GONE
            orientationBar.visibility = View.GONE
            settingsButton.animate().cancel()
            settingsButton.alpha = 1f
            settingsButton.visibility = View.VISIBLE
        }

        if (cameraPermissionDenied && !hasCameraPermission()) {
            renderCameraPermissionNeeded()
            return
        }

        when (state) {
            is CameraState.Previewing -> {
                preview.setContentSize(state.format.width, state.format.height)
                AppSettings.saveKnownFormats(this, state.supported)
                statusPanel.visibility = View.GONE
                if (!wasPreviewing) {
                    wasPreviewing = true
                    setControlsShown(true) // show the buttons when the picture first appears
                }
            }
            CameraState.NoCamera -> showStatus(
                title = getString(R.string.status_no_camera_title),
                message = getString(R.string.status_no_camera_message),
            )
            is CameraState.Connecting -> showStatus(
                title = getString(R.string.status_connecting_title),
                message = getString(R.string.status_connecting_message, state.deviceName),
                progress = true,
            )
            is CameraState.PermissionDenied -> showStatus(
                title = getString(R.string.status_usb_denied_title),
                message = getString(R.string.status_usb_denied_message, state.deviceName),
                action = getString(R.string.action_try_again) to { camera.retryPermission() },
            )
            is CameraState.Failed -> showStatus(
                title = getString(R.string.status_failed_title),
                message = getString(R.string.status_failed_message, state.deviceName, state.message),
                action = getString(R.string.action_retry) to { camera.retry() },
                secondary = getString(R.string.action_debug_tools) to {
                    startActivity(Intent(this, DebugActivity::class.java))
                },
            )
        }
    }

    private fun renderCameraPermissionNeeded() {
        // If Android will no longer show the dialog ("don't ask again"), send the user to Settings.
        val canAsk = shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
        showStatus(
            title = getString(R.string.status_camera_permission_title),
            message = getString(R.string.status_camera_permission_message),
            action = if (canAsk) {
                getString(R.string.action_grant) to { cameraPermissionRequest.launch(Manifest.permission.CAMERA) }
            } else {
                getString(R.string.action_open_app_settings) to {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
                }
            },
        )
    }

    private fun showStatus(
        title: String,
        message: String,
        progress: Boolean = false,
        action: Pair<String, () -> Unit>? = null,
        secondary: Pair<String, () -> Unit>? = null,
    ) {
        statusPanel.visibility = View.VISIBLE
        statusProgress.visibility = if (progress) View.VISIBLE else View.GONE
        statusTitle.text = title
        statusMessage.text = message
        bindButton(statusAction, action)
        bindButton(statusSecondary, secondary)
    }

    private fun bindButton(button: Button, spec: Pair<String, () -> Unit>?) {
        if (spec == null) {
            button.visibility = View.GONE
            button.setOnClickListener(null)
        } else {
            button.visibility = View.VISIBLE
            button.text = spec.first
            button.setOnClickListener { spec.second() }
        }
    }

    private companion object {
        const val AUTO_HIDE_MS = 4000L
        const val FADE_MS = 200L
    }
}
