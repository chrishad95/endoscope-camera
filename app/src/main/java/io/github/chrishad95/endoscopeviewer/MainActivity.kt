package io.github.chrishad95.endoscopeviewer

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaActionSound
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.activity.result.contract.ActivityResultContracts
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
import io.github.chrishad95.endoscopeviewer.ui.AspectRatioSurfaceView
import kotlinx.coroutines.launch

/**
 * The live preview screen: live picture (Milestone 1) and photo capture (Milestone 2).
 *
 * Lifecycle, per the spec:
 *  - onStart: start watching for the camera; it opens as soon as it is attached and permitted.
 *  - onStop (background, screen off, another screen on top): release the camera.
 *  - Rotation is handled as a configuration change (see the manifest), so turning the phone only
 *    resizes the preview instead of closing and reopening the camera.
 *  - Unplug returns to the waiting screen; plugging back in reconnects without a restart.
 *
 * Photos: the shutter button or either volume key saves a JPG (see [CaptureViewModel]); the
 * thumbnail opens the last photo in the gallery.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var camera: CameraManager
    private val captureModel: CaptureViewModel by viewModels()

    private lateinit var preview: AspectRatioSurfaceView
    private lateinit var statusPanel: View
    private lateinit var statusProgress: ProgressBar
    private lateinit var statusTitle: TextView
    private lateinit var statusMessage: TextView
    private lateinit var statusAction: Button
    private lateinit var statusSecondary: Button
    private lateinit var captureBar: View
    private lateinit var thumbnail: ImageView
    private lateinit var flash: View

    /** The system camera click; loaded once so it plays without delay. */
    private val shutterSound = MediaActionSound()

    /** Volume key presses we used as a shutter, so their key-up doesn't reach the system either. */
    private var consumedKeyDown = false

    /** Android only lets apps open USB video devices while they hold the CAMERA permission. */
    private var cameraPermissionDenied = false

    private val cameraPermissionRequest = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        cameraPermissionDenied = !granted
        if (granted) camera.start() else render(camera.state.value)
    }

    /** Android 8–9 only (see PhotoStore). */
    private val storagePermissionRequest = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) takePhoto() else Toast.makeText(this, R.string.storage_permission_needed, Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)

        camera = UvcCameraManager(this)
        shutterSound.load(MediaActionSound.SHUTTER_CLICK)

        preview = findViewById(R.id.preview)
        statusPanel = findViewById(R.id.statusPanel)
        statusProgress = findViewById(R.id.statusProgress)
        statusTitle = findViewById(R.id.statusTitle)
        statusMessage = findViewById(R.id.statusMessage)
        statusAction = findViewById(R.id.statusAction)
        statusSecondary = findViewById(R.id.statusSecondary)
        captureBar = findViewById(R.id.captureBar)
        thumbnail = findViewById(R.id.thumbnail)
        flash = findViewById(R.id.flash)
        val settingsButton = findViewById<ImageButton>(R.id.settingsButton)

        // The preview runs edge to edge; keep the gear button and the status text clear of
        // the status bar, navigation bar and camera cutout.
        val margin = resources.getDimensionPixelSize(R.dimen.overlay_margin)
        val barPadding = captureBar.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            settingsButton.updateLayoutParams<android.widget.FrameLayout.LayoutParams> {
                topMargin = margin + bars.top
                rightMargin = margin + bars.right
            }
            statusPanel.updatePadding(top = bars.top, bottom = bars.bottom)
            captureBar.updatePadding(
                left = barPadding + bars.left,
                right = barPadding + bars.right,
                bottom = barPadding + bars.bottom,
            )
            insets
        }

        preview.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = camera.setPreviewSurface(holder.surface)
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
            override fun surfaceDestroyed(holder: SurfaceHolder) = camera.setPreviewSurface(null)
        })

        settingsButton.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        findViewById<View>(R.id.shutterButton).setOnClickListener { takePhoto() }
        thumbnail.setOnClickListener { openLastPhoto() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { camera.state.collect(::render) }
                launch {
                    captureModel.lastPhoto.collect { photo ->
                        thumbnail.visibility = if (photo == null) View.GONE else View.VISIBLE
                        if (photo?.thumbnail != null) thumbnail.setImageBitmap(photo.thumbnail) else thumbnail.setImageDrawable(null)
                    }
                }
                launch {
                    captureModel.errors.collect { message ->
                        Toast.makeText(this@MainActivity, getString(R.string.photo_save_failed, message), Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        captureModel.checkLastPhotoStillExists()
        if (hasCameraPermission()) {
            cameraPermissionDenied = false
            camera.start()
        } else if (!cameraPermissionDenied) {
            cameraPermissionRequest.launch(Manifest.permission.CAMERA)
        } else {
            render(camera.state.value)
        }
    }

    override fun onStop() {
        super.onStop()
        camera.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
        shutterSound.release()
    }

    private fun hasCameraPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    // ------------------------------------------------------------------ photos

    private val canTakePhoto get() = camera.state.value is CameraState.Previewing && statusPanel.visibility != View.VISIBLE

    private fun takePhoto() {
        if (!canTakePhoto) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            storagePermissionRequest.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        if (captureModel.capture(camera, resources.getDimensionPixelSize(R.dimen.thumbnail_size))) {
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

    private fun openLastPhoto() {
        val photo = captureModel.lastPhoto.value ?: return
        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(photo.uri, "image/jpeg")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(view)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.no_gallery_app, Toast.LENGTH_SHORT).show()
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
        // Only keep the screen awake while there is a picture to look at.
        if (state is CameraState.Previewing) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        captureBar.visibility = View.GONE
        if (cameraPermissionDenied && !hasCameraPermission()) {
            renderCameraPermissionNeeded()
            return
        }

        when (state) {
            is CameraState.Previewing -> {
                preview.setAspectRatio(state.width, state.height)
                statusPanel.visibility = View.GONE
                captureBar.visibility = View.VISIBLE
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
}
