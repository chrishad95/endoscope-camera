package io.github.chrishad95.endoscopeviewer.debug

import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.chrishad95.endoscopeviewer.usb.ControlState
import io.github.chrishad95.endoscopeviewer.usb.Uvc
import io.github.chrishad95.endoscopeviewer.usb.UvcDescriptorParser
import io.github.chrishad95.endoscopeviewer.usb.UvcSession
import io.github.chrishad95.endoscopeviewer.util.AppLog
import io.github.chrishad95.endoscopeviewer.util.Hex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class DebugUiState(
    val status: String = "No camera attached. Plug in the endoscope.",
    val connected: Boolean = false,
    val streaming: Boolean = false,
    val busy: Boolean = false,
    val controls: List<ControlState> = emptyList(),
)

/**
 * Owns the USB connection for the debug screen. Living in a ViewModel means the connection
 * survives screen rotation; the activity tells us when the app really goes to the background.
 */
class DebugViewModel(app: Application) : AndroidViewModel(app) {

    private val usbManager = app.getSystemService(UsbManager::class.java)
    /** USB I/O runs on Dispatchers.IO, one operation at a time. */
    private val usbLock = Mutex()
    private var session: UvcSession? = null

    private val _state = MutableStateFlow(DebugUiState())
    val state: StateFlow<DebugUiState> = _state.asStateFlow()
    val log: StateFlow<List<String>> = AppLog.lines

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    AppLog.d("USB permission for ${device?.deviceName}: ${if (granted) "granted" else "DENIED"}")
                    if (granted && device != null) open(device)
                    else setStatus("USB permission denied. Tap Connect to ask again.")
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> device?.let { onDeviceAttached(it) }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    AppLog.d("Detached: ${device?.let(::describe)}")
                    if (device != null && device.deviceName == session?.device?.deviceName) {
                        closeSession("Camera unplugged. Plug it back in and tap Connect.")
                    }
                }
            }
        }
    }

    init {
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        // NOT_EXPORTED: our permission broadcast comes from our own PendingIntent, and the
        // attach/detach broadcasts are protected system broadcasts, which are still delivered.
        ContextCompat.registerReceiver(app, usbReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        findCamera()?.let { setStatus("Camera found: ${describe(it)}. Tap Connect.") }
    }

    override fun onCleared() {
        getApplication<Application>().unregisterReceiver(usbReceiver)
        session?.close()
        session = null
    }

    // ------------------------------------------------------------------ connection

    /** Called for the USB_DEVICE_ATTACHED intent that launched the activity, or the broadcast. */
    fun onDeviceAttached(device: UsbDevice) {
        AppLog.d("Attached: ${describe(device)}")
        if (!isVideoDevice(device)) {
            AppLog.d("Not a USB Video Class device, ignoring")
            return
        }
        if (session == null) setStatus("Camera attached: ${describe(device)}. Tap Connect.")
    }

    /** Requires the CAMERA runtime permission (checked by the activity). */
    fun connect() {
        if (session != null) return
        val device = findCamera() ?: run {
            setStatus("No USB video device found. Check the cable/adapter and that the phone supports USB OTG.")
            AppLog.w("No UVC device in UsbManager.deviceList (${usbManager.deviceList.size} USB devices total)")
            usbManager.deviceList.values.forEach { AppLog.d("  present: ${describe(it)}") }
            return
        }
        if (usbManager.hasPermission(device)) {
            open(device)
        } else {
            AppLog.d("Requesting USB permission for ${describe(device)}")
            // The system fills in the device and the result as extras, so the PendingIntent must be
            // mutable; Android 14+ only allows that for an explicit intent, hence setPackage().
            val intent = Intent(ACTION_USB_PERMISSION).setPackage(getApplication<Application>().packageName)
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            usbManager.requestPermission(device, PendingIntent.getBroadcast(getApplication(), 0, intent, flags))
            setStatus("Waiting for USB permission...")
        }
    }

    /** True when we disconnected only because the screen went to the background. */
    private var reconnectOnForeground = false

    /**
     * Reconnects silently when returning to the foreground, but only if this screen was connected
     * before. It must not grab the camera on first open: the preview screen may still be
     * releasing it.
     */
    fun onForeground() {
        if (!reconnectOnForeground) return
        reconnectOnForeground = false
        val device = findCamera() ?: return
        if (session == null && usbManager.hasPermission(device)) {
            AppLog.d("Back in foreground, reconnecting")
            open(device)
        }
    }

    /** Spec: release the camera when the app goes to the background. */
    fun onBackground() {
        if (session != null) {
            reconnectOnForeground = true
            closeSession("Disconnected while in background.")
        }
    }

    fun disconnect() = closeSession("Disconnected.")

    private fun open(device: UsbDevice) = usbWork("Opening ${describe(device)}...") {
        if (session != null) return@usbWork
        val connection = usbManager.openDevice(device) ?: run {
            AppLog.w("openDevice() returned null (permission missing or device gone)")
            setStatus("Could not open the camera. Unplug, replug and try again.")
            return@usbWork
        }
        val raw = connection.rawDescriptors ?: ByteArray(0)
        val info = UvcDescriptorParser.parse(raw)
        val s = UvcSession(device, connection, info)
        session = s
        AppLog.d("=== Descriptors (${raw.size} bytes) ===")
        info.dump.forEach(AppLog::d)
        s.claimControlInterface()
        _state.update {
            it.copy(
                connected = true, controls = emptyList(),
                status = "Connected: ${describe(device)}  UVC ${"%x.%02x".format(info.bcdUvc shr 8, info.bcdUvc and 0xFF)}",
            )
        }
    }

    private fun closeSession(status: String) {
        val s = session ?: run { setStatus(status); return }
        session = null
        _state.update { it.copy(connected = false, streaming = false, controls = emptyList(), status = status) }
        viewModelScope.launch(Dispatchers.IO) { usbLock.withLock { s.close() } }
    }

    // ------------------------------------------------------------------ controls

    fun probeControls(scanAllXu: Boolean) = usbWork(if (scanAllXu) "Scanning XU selectors 1..${UvcSession.MAX_XU_SCAN}..." else "Probing controls...") {
        val s = session ?: return@usbWork
        val controls = s.probeAll(scanAllXu)
        _state.update { it.copy(controls = controls, status = "${controls.size} controls found. Watch the LED while you try them.") }
    }

    fun refreshControl(c: ControlState) = usbWork(null) {
        val s = session ?: return@usbWork
        s.readControl(c.unitKind, c.unitId, c.selector, c.name, c.length, c.declared)?.let { replaceControl(it) }
    }

    fun setControl(c: ControlState, data: ByteArray) = usbWork(null) {
        val s = session ?: return@usbWork
        AppLog.d(">>> ${c.name}: set ${Hex.value(data)}")
        s.set(c.unitId, c.selector, data)
        s.get(Uvc.GET_CUR, c.unitId, c.selector, c.length)?.let { cur -> replaceControl(c.copy(cur = cur)) }
    }

    private fun replaceControl(updated: ControlState) =
        _state.update { st -> st.copy(controls = st.controls.map { if (it.key == updated.key) updated else it }) }

    // ------------------------------------------------------------------ raw + stream

    fun rawTransfer(requestType: Int, request: Int, value: Int, index: Int, data: ByteArray, inLength: Int) = usbWork(null) {
        session?.rawTransfer(requestType, request, value, index, data, inLength) ?: AppLog.w("Not connected")
    }

    fun toggleStreamTest() = usbWork(null) {
        val s = session ?: return@usbWork
        if (s.streaming) s.stopStreamTest() else s.startStreamTest()
        _state.update { it.copy(streaming = s.streaming) }
    }

    // ------------------------------------------------------------------ report

    /** A plain-text report to send back to the developer, including all descriptors and logs. */
    fun buildReport(): String = buildString {
        appendLine("Endoscope Viewer - Milestone 0 discovery report")
        appendLine("Phone: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        val s = session
        if (s == null) {
            appendLine("No camera connected at report time.")
        } else {
            appendLine("Camera: ${describe(s.device)}")
            appendLine("Declared max power: ${s.info.maxPowerMa} mA")
            appendLine()
            appendLine("== Parsed descriptors ==")
            s.info.dump.forEach(::appendLine)
            appendLine()
            appendLine("== Raw descriptors (${s.rawDescriptors.size} bytes) ==")
            s.rawDescriptors.toList().chunked(32).forEach { appendLine(Hex.of(it.toByteArray())) }
        }
        appendLine()
        appendLine("== Controls (last probe) ==")
        _state.value.controls.forEach { appendLine(controlSummary(it)) }
        appendLine()
        appendLine("== Log ==")
        AppLog.lines.value.forEach(::appendLine)
    }

    // ------------------------------------------------------------------ helpers

    /** Runs blocking USB work off the main thread, serialized, with a busy indicator. */
    private fun usbWork(status: String?, block: suspend () -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            usbLock.withLock {
                _state.update { it.copy(busy = true, status = status ?: it.status) }
                try {
                    block()
                } catch (e: Exception) {
                    AppLog.w("Error: ${e.javaClass.simpleName}: ${e.message}")
                    setStatus("Error: ${e.message}")
                } finally {
                    _state.update { it.copy(busy = false) }
                }
            }
        }
    }

    private fun setStatus(status: String) = _state.update { it.copy(status = status) }

    private fun findCamera(): UsbDevice? = usbManager.deviceList.values.firstOrNull(::isVideoDevice)

    private fun isVideoDevice(d: UsbDevice) =
        d.deviceClass == Uvc.CLASS_VIDEO || (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == Uvc.CLASS_VIDEO }

    private fun describe(d: UsbDevice): String {
        // Product/manufacturer strings need permission on recent Android; fall back to IDs.
        val name = runCatching { listOfNotNull(d.manufacturerName, d.productName).joinToString(" ") }.getOrNull().orEmpty()
        return "${name.ifBlank { "USB device" }} [VID ${Hex.word(d.vendorId)} PID ${Hex.word(d.productId)}] ${d.deviceName}"
    }

    companion object {
        private const val ACTION_USB_PERMISSION = "io.github.chrishad95.endoscopeviewer.USB_PERMISSION"

        fun controlSummary(c: ControlState) = buildString {
            append("${c.unitKind.label} ${c.unitId} sel ${Hex.byte(c.selector)} ${c.name}")
            if (!c.declared) append(" [undeclared]")
            append("  len=${c.length} ${Uvc.infoText(c.info)}")
            append("  cur=${Hex.value(c.cur)} min=${Hex.value(c.min)} max=${Hex.value(c.max)}")
            append(" res=${Hex.value(c.res)} def=${Hex.value(c.def)}")
        }
    }
}
