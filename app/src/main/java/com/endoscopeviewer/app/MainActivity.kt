package com.endoscopeviewer.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.endoscopeviewer.app.debug.DebugUiState
import com.endoscopeviewer.app.debug.DebugViewModel
import com.endoscopeviewer.app.usb.ControlState
import com.endoscopeviewer.app.usb.Uvc
import com.endoscopeviewer.app.util.AppLog
import com.endoscopeviewer.app.util.Hex
import kotlinx.coroutines.launch

/**
 * Milestone 0: a debug screen for discovering how the endoscope works, in particular its LED.
 * In Milestone 1 this becomes a secondary screen behind the live preview.
 */
class MainActivity : AppCompatActivity() {

    private val vm: DebugViewModel by viewModels()

    private lateinit var statusText: TextView
    private lateinit var busy: ProgressBar
    private lateinit var connectButton: Button
    private lateinit var disconnectButton: Button
    private lateinit var probeButton: Button
    private lateinit var scanXuButton: Button
    private lateinit var streamButton: Button
    private lateinit var controlsEmpty: TextView
    private lateinit var controlsContainer: LinearLayout
    private lateinit var logText: TextView

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) vm.connect() else showPermissionRationale()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)

        // Keep content clear of the status bar, navigation bar and display cutouts.
        val content = findViewById<View>(R.id.content)
        val basePadding = content.paddingLeft
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            content.updatePadding(
                left = basePadding + bars.left, top = basePadding + bars.top,
                right = basePadding + bars.right, bottom = basePadding + bars.bottom,
            )
            insets
        }

        statusText = findViewById(R.id.statusText)
        busy = findViewById(R.id.busy)
        connectButton = findViewById(R.id.connectButton)
        disconnectButton = findViewById(R.id.disconnectButton)
        probeButton = findViewById(R.id.probeButton)
        scanXuButton = findViewById(R.id.scanXuButton)
        streamButton = findViewById(R.id.streamButton)
        controlsEmpty = findViewById(R.id.controlsEmpty)
        controlsContainer = findViewById(R.id.controlsContainer)
        logText = findViewById(R.id.logText)

        connectButton.setOnClickListener { connectWithPermission() }
        disconnectButton.setOnClickListener { vm.disconnect() }
        probeButton.setOnClickListener { vm.probeControls(scanAllXu = false) }
        scanXuButton.setOnClickListener { vm.probeControls(scanAllXu = true) }
        streamButton.setOnClickListener { vm.toggleStreamTest() }
        findViewById<Button>(R.id.shareButton).setOnClickListener { shareReport() }
        findViewById<Button>(R.id.copyButton).setOnClickListener { copyReport() }
        findViewById<Button>(R.id.clearLogButton).setOnClickListener { AppLog.clear() }
        findViewById<Button>(R.id.rawSendButton).setOnClickListener { sendRawTransfer() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { vm.state.collect(::render) }
                // Show only the newest lines on screen; the full log goes into the report.
                launch { vm.log.collect { lines -> logText.text = lines.takeLast(300).joinToString("\n") } }
            }
        }

        if (savedInstanceState == null) handleUsbIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleUsbIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        vm.onForeground()
    }

    override fun onStop() {
        super.onStop()
        // Rotation also passes through onStop; keep the connection in that case.
        if (!isChangingConfigurations) vm.onBackground()
    }

    /** The app was launched (or re-targeted) because a matching USB device was plugged in. */
    private fun handleUsbIntent(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)?.let(vm::onDeviceAttached)
    }

    private fun connectWithPermission() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            vm.connect()
        } else if (shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
            showPermissionRationale()
        } else {
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun showPermissionRationale() {
        AlertDialog.Builder(this)
            .setMessage(R.string.camera_permission_rationale)
            .setPositiveButton("Retry") { _, _ -> cameraPermission.launch(Manifest.permission.CAMERA) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ------------------------------------------------------------------ rendering

    private fun render(s: DebugUiState) {
        statusText.text = s.status
        busy.visibility = if (s.busy) View.VISIBLE else View.INVISIBLE
        connectButton.isEnabled = !s.connected
        disconnectButton.isEnabled = s.connected
        probeButton.isEnabled = s.connected && !s.busy
        scanXuButton.isEnabled = s.connected && !s.busy
        streamButton.isEnabled = s.connected && !s.busy
        streamButton.setText(if (s.streaming) R.string.btn_stream_stop else R.string.btn_stream_start)

        controlsEmpty.visibility = if (s.controls.isEmpty()) View.VISIBLE else View.GONE
        controlsContainer.removeAllViews()
        s.controls.forEach { controlsContainer.addView(controlRow(it, enabled = !s.busy)) }
    }

    /** One control: its values plus quick buttons to set MIN / MAX / DEF or a custom value. */
    private fun controlRow(c: ControlState, enabled: Boolean): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, dp(4))
        }
        row.addView(TextView(this).apply {
            text = "${c.name}  (${c.unitKind.label} ${c.unitId}, selector ${Hex.byte(c.selector)})" +
                if (c.declared) "" else "  [undeclared]"
            setTypeface(typeface, Typeface.BOLD)
        })
        row.addView(TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 12f
            text = "len=${c.length}  ${Uvc.infoText(c.info)}\n" +
                "cur=${Hex.value(c.cur)}\nmin=${Hex.value(c.min)}  max=${Hex.value(c.max)}\n" +
                "res=${Hex.value(c.res)}  def=${Hex.value(c.def)}"
        })
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun add(label: String, available: Boolean, action: () -> Unit) {
            buttons.addView(Button(this, null, android.R.attr.borderlessButtonStyle).apply {
                text = label
                isEnabled = enabled && available
                setOnClickListener { action() }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        add("Get", true) { vm.refreshControl(c) }
        add("Min", c.canSet && c.min != null) { c.min?.let { vm.setControl(c, it) } }
        add("Max", c.canSet && c.max != null) { c.max?.let { vm.setControl(c, it) } }
        add("Def", c.canSet && c.def != null) { c.def?.let { vm.setControl(c, it) } }
        add("Set…", c.canSet) { promptValue(c) }
        row.addView(buttons)
        return row
    }

    /** Accepts a number (decimal, or 0x-prefixed hex), or raw bytes like "01 00". */
    private fun promptValue(c: ControlState) {
        val input = EditText(this).apply {
            hint = "e.g. 255, 0xFF, or bytes: 01 00"
            setText(c.cur?.let { Hex.of(it) } ?: "")
        }
        AlertDialog.Builder(this)
            .setTitle("Set ${c.name} (${c.length} bytes)")
            .setView(input)
            .setPositiveButton("Set") { _, _ ->
                val bytes = parseControlValue(input.text.toString(), c.length)
                if (bytes == null) toast("Could not parse value") else vm.setControl(c, bytes)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun parseControlValue(text: String, length: Int): ByteArray? {
        val t = text.trim()
        // Spaces mean a byte list; otherwise treat it as one number in little-endian order.
        if (t.contains(' ')) return Hex.parseBytes(t)?.takeIf { it.isNotEmpty() }
        val number = when {
            t.startsWith("0x", ignoreCase = true) -> t.substring(2).toLongOrNull(16)
            else -> t.toLongOrNull()
        } ?: return null
        return Hex.toLe(number, length)
    }

    // ------------------------------------------------------------------ raw transfer

    private fun sendRawTransfer() {
        fun field(id: Int) = findViewById<EditText>(id).text.toString()
        val type = Hex.parseInt(field(R.id.rawType))
        val request = Hex.parseInt(field(R.id.rawRequest))
        val value = Hex.parseInt(field(R.id.rawValue))
        val index = Hex.parseInt(field(R.id.rawIndex))
        if (type == null || request == null || value == null || index == null) {
            toast("bmRequestType, bRequest, wValue and wIndex must be hex numbers")
            return
        }
        val dataText = field(R.id.rawData).trim()
        if (type and 0x80 != 0) {
            val length = dataText.toIntOrNull()?.takeIf { it in 1..4096 } ?: run { toast("IN transfer: enter a length in bytes"); return }
            vm.rawTransfer(type, request, value, index, ByteArray(0), length)
        } else {
            val data = Hex.parseBytes(dataText) ?: run { toast("OUT transfer: data must be hex bytes"); return }
            vm.rawTransfer(type, request, value, index, data, 0)
        }
    }

    // ------------------------------------------------------------------ report

    private fun shareReport() {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Endoscope discovery report")
            putExtra(Intent.EXTRA_TEXT, vm.buildReport())
        }
        startActivity(Intent.createChooser(send, "Share report"))
    }

    private fun copyReport() {
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("Endoscope report", vm.buildReport()))
        toast(getString(R.string.report_copied))
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
