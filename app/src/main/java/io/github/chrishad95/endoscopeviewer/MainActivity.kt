package io.github.chrishad95.endoscopeviewer

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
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
import io.github.chrishad95.endoscopeviewer.debug.DebugActivity
import io.github.chrishad95.endoscopeviewer.settings.SettingsActivity
import io.github.chrishad95.endoscopeviewer.ui.AspectRatioSurfaceView
import kotlinx.coroutines.launch

/**
 * The live preview screen (Milestone 1).
 *
 * Lifecycle, per the spec:
 *  - onStart: start watching for the camera; it opens as soon as it is attached and permitted.
 *  - onStop (background, screen off, another screen on top): release the camera.
 *  - Rotation is handled as a configuration change (see the manifest), so turning the phone only
 *    resizes the preview instead of closing and reopening the camera.
 *  - Unplug returns to the waiting screen; plugging back in reconnects without a restart.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var camera: CameraManager

    private lateinit var preview: AspectRatioSurfaceView
    private lateinit var statusPanel: View
    private lateinit var statusProgress: ProgressBar
    private lateinit var statusTitle: TextView
    private lateinit var statusMessage: TextView
    private lateinit var statusAction: Button
    private lateinit var statusSecondary: Button

    /** Android only lets apps open USB video devices while they hold the CAMERA permission. */
    private var cameraPermissionDenied = false

    private val cameraPermissionRequest = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        cameraPermissionDenied = !granted
        if (granted) camera.start() else render(camera.state.value)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)

        camera = UvcCameraManager(this)

        preview = findViewById(R.id.preview)
        statusPanel = findViewById(R.id.statusPanel)
        statusProgress = findViewById(R.id.statusProgress)
        statusTitle = findViewById(R.id.statusTitle)
        statusMessage = findViewById(R.id.statusMessage)
        statusAction = findViewById(R.id.statusAction)
        statusSecondary = findViewById(R.id.statusSecondary)
        val settingsButton = findViewById<ImageButton>(R.id.settingsButton)

        // The preview runs edge to edge; keep the gear button and the status text clear of
        // the status bar, navigation bar and camera cutout.
        val margin = resources.getDimensionPixelSize(R.dimen.overlay_margin)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            settingsButton.updateLayoutParams<android.widget.FrameLayout.LayoutParams> {
                topMargin = margin + bars.top
                rightMargin = margin + bars.right
            }
            statusPanel.updatePadding(top = bars.top, bottom = bars.bottom)
            insets
        }

        preview.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = camera.setPreviewSurface(holder.surface)
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
            override fun surfaceDestroyed(holder: SurfaceHolder) = camera.setPreviewSurface(null)
        })

        settingsButton.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                camera.state.collect(::render)
            }
        }
    }

    override fun onStart() {
        super.onStart()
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

    private fun hasCameraPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    // ------------------------------------------------------------------ rendering

    private fun render(state: CameraState) {
        // Only keep the screen awake while there is a picture to look at.
        if (state is CameraState.Previewing) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        if (cameraPermissionDenied && !hasCameraPermission()) {
            renderCameraPermissionNeeded()
            return
        }

        when (state) {
            is CameraState.Previewing -> {
                preview.setAspectRatio(state.width, state.height)
                statusPanel.visibility = View.GONE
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
