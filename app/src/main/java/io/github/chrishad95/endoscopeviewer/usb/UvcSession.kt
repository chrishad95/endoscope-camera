package io.github.chrishad95.endoscopeviewer.usb

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import io.github.chrishad95.endoscopeviewer.util.AppLog
import io.github.chrishad95.endoscopeviewer.util.Hex

/** Result of probing one control. Values are raw little-endian bytes as returned by the camera. */
@Suppress("ArrayInDataClass")
data class ControlState(
    val unitKind: UnitKind,
    val unitId: Int,
    val selector: Int,
    val name: String,
    val length: Int,
    val info: Int?,
    val cur: ByteArray?,
    val min: ByteArray?,
    val max: ByteArray?,
    val res: ByteArray?,
    val def: ByteArray?,
    /** False for extension-unit selectors that responded but were not declared in bmControls. */
    val declared: Boolean = true,
) {
    val key get() = "$unitId:$selector"
    val canSet get() = info == null || info and 0x02 != 0
}

/**
 * An open USB connection to one UVC camera, used by the Milestone 0 debug tools.
 *
 * All calls are blocking USB I/O: call them from a background thread, one at a time.
 *
 * UVC requests are control transfers on endpoint 0:
 *  - bmRequestType 0x21 (SET) / 0xA1 (GET): class request addressed to an interface
 *  - wValue  = control selector << 8
 *  - wIndex  = (unit or terminal ID << 8) | interface number
 */
class UvcSession(
    val device: UsbDevice,
    private val connection: UsbDeviceConnection,
    val info: UvcInfo,
) {
    val rawDescriptors: ByteArray = connection.rawDescriptors ?: ByteArray(0)
    private val claimed = mutableListOf<UsbInterface>()
    var streaming = false
        private set

    private val vcInterface: Int get() = info.controlInterface ?: 0

    /**
     * Linux only accepts interface-addressed control transfers from the process that has
     * claimed the interface. force=true detaches a kernel driver (e.g. uvcvideo) if one is bound.
     */
    fun claimControlInterface(): Boolean {
        val intf = findInterface(vcInterface, 0) ?: run {
            AppLog.w("No Video Control interface found")
            return false
        }
        return claim(intf)
    }

    fun close() {
        if (streaming) stopStreamTest()
        claimed.forEach { runCatching { connection.releaseInterface(it) } }
        claimed.clear()
        connection.close()
        AppLog.d("Connection closed")
    }

    // ---------------------------------------------------------------- UVC unit requests

    fun get(request: Int, unitId: Int, selector: Int, length: Int, quiet: Boolean = false): ByteArray? {
        val buf = ByteArray(length)
        val wValue = selector shl 8
        val wIndex = (unitId shl 8) or vcInterface
        val n = connection.controlTransfer(Uvc.REQ_TYPE_GET, request, wValue, wIndex, buf, length, TIMEOUT_MS)
        if (!quiet || n >= 0) {
            AppLog.d("${Uvc.requestName(request)} unit=$unitId sel=${Hex.byte(selector)} len=$length -> " +
                if (n < 0) "FAILED (stall/unsupported)" else Hex.of(buf, 0, n))
        }
        return if (n < 0) null else buf.copyOf(n)
    }

    fun set(unitId: Int, selector: Int, data: ByteArray): Boolean {
        val wValue = selector shl 8
        val wIndex = (unitId shl 8) or vcInterface
        val n = connection.controlTransfer(Uvc.REQ_TYPE_SET, Uvc.SET_CUR, wValue, wIndex, data, data.size, TIMEOUT_MS)
        AppLog.d("SET_CUR unit=$unitId sel=${Hex.byte(selector)} data=${Hex.of(data)} -> ${if (n < 0) "FAILED" else "OK ($n bytes)"}")
        return n >= 0
    }

    /** Reads INFO, MIN, MAX, RES, DEF and CUR for one control. */
    fun readControl(kind: UnitKind, unitId: Int, selector: Int, name: String, knownLength: Int?, declared: Boolean = true): ControlState? {
        val infoByte = get(Uvc.GET_INFO, unitId, selector, 1, quiet = !declared)?.firstOrNull()?.toInt()?.and(0xFF)
        if (!declared && infoByte == null) return null // undeclared selector that does not exist
        // Extension unit controls have vendor-defined sizes, which GET_LEN reports.
        val length = knownLength
            ?: get(Uvc.GET_LEN, unitId, selector, 2)?.takeIf { it.size == 2 }?.let { Hex.le(it, 0, 2).toInt() }
            ?: 1
        return ControlState(
            unitKind = kind, unitId = unitId, selector = selector, name = name, length = length, info = infoByte,
            cur = get(Uvc.GET_CUR, unitId, selector, length),
            min = get(Uvc.GET_MIN, unitId, selector, length),
            max = get(Uvc.GET_MAX, unitId, selector, length),
            res = get(Uvc.GET_RES, unitId, selector, length),
            def = get(Uvc.GET_DEF, unitId, selector, length),
            declared = declared,
        )
    }

    /** Probes every control the descriptors declare. With [scanAllXu], also tries undeclared XU selectors. */
    fun probeAll(scanAllXu: Boolean): List<ControlState> {
        val result = mutableListOf<ControlState>()
        for (unit in info.units) {
            when (unit.kind) {
                UnitKind.CAMERA_TERMINAL, UnitKind.PROCESSING_UNIT -> {
                    val table = if (unit.kind == UnitKind.CAMERA_TERMINAL) UvcControlTables.CAMERA_TERMINAL else UvcControlTables.PROCESSING_UNIT
                    AppLog.d("--- Probing ${unit.kind.label} id=${unit.id}")
                    table.filter { (unit.bmControls shr it.bit) and 1L == 1L }.forEach { def ->
                        readControl(unit.kind, unit.id, def.selector, def.name, def.size)?.let(result::add)
                    }
                }
                UnitKind.EXTENSION_UNIT -> {
                    AppLog.d("--- Probing Extension Unit id=${unit.id} guid=${unit.guid}")
                    // XU selector n corresponds to bmControls bit n-1.
                    val declared = (0 until unit.controlSize * 8).filter { (unit.bmControls shr it) and 1L == 1L }.map { it + 1 }.toSet()
                    val selectors = if (scanAllXu) (1..MAX_XU_SCAN).toSet() + declared else declared
                    selectors.sorted().forEach { sel ->
                        readControl(unit.kind, unit.id, sel, "XU ${unit.id} selector $sel", null, declared = sel in declared)
                            ?.let(result::add)
                    }
                }
                else -> Unit
            }
        }
        AppLog.d("Probe finished: ${result.size} controls responded")
        return result
    }

    // ---------------------------------------------------------------- raw transfers

    /**
     * Sends an arbitrary control transfer, for replaying commands found in the vendor app.
     * For IN transfers (bit 7 of [requestType] set) [data] is ignored and [inLength] bytes are read.
     */
    fun rawTransfer(requestType: Int, request: Int, value: Int, index: Int, data: ByteArray, inLength: Int): ByteArray? {
        val isIn = requestType and 0x80 != 0
        val buf = if (isIn) ByteArray(inLength) else data
        val n = connection.controlTransfer(requestType, request, value, index, buf, buf.size, TIMEOUT_MS)
        val what = "RAW type=${Hex.byte(requestType)} req=${Hex.byte(request)} value=${Hex.word(value)} index=${Hex.word(index)}"
        return if (n < 0) {
            AppLog.w("$what ${if (isIn) "len=$inLength" else "data=${Hex.of(data)}"} -> FAILED (stall, timeout or not claimed)")
            null
        } else {
            AppLog.d("$what -> ${if (isIn) "IN ${Hex.of(buf, 0, n)}" else "OUT ok, $n bytes: ${Hex.of(data)}"}")
            buf.copyOf(n)
        }
    }

    // ---------------------------------------------------------------- stream test

    /**
     * Some endoscopes only switch the LED on (or only accept LED commands) while video is
     * streaming. Android's Java USB API cannot read isochronous video, but we can still make the
     * camera *start* streaming: negotiate a format with PROBE/COMMIT, then select an alternate
     * setting with bandwidth. The data is simply not read. Stop restores alternate setting 0.
     */
    fun startStreamTest(): Boolean {
        val vs = info.streamingInterfaces.firstOrNull() ?: run { AppLog.w("No streaming interface"); return false }
        val alt0 = findInterface(vs, 0) ?: return false
        if (!claim(alt0)) return false

        val probeLength = when {
            info.bcdUvc >= 0x0150 -> 48
            info.bcdUvc >= 0x0110 -> 34
            else -> 26
        }
        val format = info.formats.firstOrNull { it.type == "MJPEG" } ?: info.formats.firstOrNull()
        val frame = format?.frames?.firstOrNull()
        if (format == null || frame == null) { AppLog.w("No format/frame descriptors found"); return false }

        // Start from the camera's current probe values, then request the format and frame we want.
        val probe = vsGet(vs, Uvc.VS_PROBE_CONTROL, probeLength)?.copyOf(probeLength) ?: ByteArray(probeLength)
        Hex.toLe(1, 2).copyInto(probe, 0)                     // bmHint: keep dwFrameInterval fixed
        probe[2] = format.index.toByte()                       // bFormatIndex
        probe[3] = frame.index.toByte()                        // bFrameIndex
        if (frame.defaultInterval > 0) Hex.toLe(frame.defaultInterval, 4).copyInto(probe, 4) // dwFrameInterval
        AppLog.d("Stream test: ${format.type} ${frame.width}x${frame.height} on interface $vs")

        if (!vsSet(vs, Uvc.VS_PROBE_CONTROL, probe)) return false
        val negotiated = vsGet(vs, Uvc.VS_PROBE_CONTROL, probeLength) ?: probe
        if (!vsSet(vs, Uvc.VS_COMMIT_CONTROL, negotiated)) return false

        // Isochronous cameras start sending when an alternate setting with an endpoint is selected.
        // Bulk cameras have only alt 0 and start after COMMIT.
        val alt = info.altSettings.filter { it.interfaceNumber == vs && it.alternateSetting > 0 }
            .maxByOrNull { a -> a.endpoints.maxOfOrNull { it.bandwidth } ?: 0 }
        if (alt != null) {
            val intf = findInterface(vs, alt.alternateSetting) ?: return false
            val ok = connection.setInterface(intf)
            AppLog.d("setInterface #$vs alt ${alt.alternateSetting} -> ${if (ok) "OK" else "FAILED"}")
            if (!ok) return false
        } else {
            AppLog.d("No alternate settings: bulk-streaming camera, COMMIT should have started it")
        }
        streaming = true
        AppLog.d("Stream test running. Watch the LED, and try controls now.")
        return true
    }

    fun stopStreamTest() {
        val vs = info.streamingInterfaces.firstOrNull() ?: return
        findInterface(vs, 0)?.let {
            val ok = connection.setInterface(it)
            AppLog.d("Stream test stopped (alt 0) -> ${if (ok) "OK" else "FAILED"}")
        }
        streaming = false
    }

    private fun vsGet(vs: Int, selector: Int, length: Int): ByteArray? {
        val buf = ByteArray(length)
        val n = connection.controlTransfer(Uvc.REQ_TYPE_GET, Uvc.GET_CUR, selector shl 8, vs, buf, length, TIMEOUT_MS)
        AppLog.d("VS GET_CUR ${if (selector == 1) "PROBE" else "COMMIT"} -> ${if (n < 0) "FAILED" else Hex.of(buf, 0, n)}")
        return if (n < 0) null else buf.copyOf(n)
    }

    private fun vsSet(vs: Int, selector: Int, data: ByteArray): Boolean {
        val n = connection.controlTransfer(Uvc.REQ_TYPE_SET, Uvc.SET_CUR, selector shl 8, vs, data, data.size, TIMEOUT_MS)
        AppLog.d("VS SET_CUR ${if (selector == 1) "PROBE" else "COMMIT"} ${Hex.of(data)} -> ${if (n < 0) "FAILED" else "OK"}")
        return n >= 0
    }

    // ---------------------------------------------------------------- helpers

    private fun claim(intf: UsbInterface): Boolean {
        if (claimed.any { it.id == intf.id }) return true
        val ok = connection.claimInterface(intf, true)
        AppLog.d("claimInterface #${intf.id} -> ${if (ok) "OK" else "FAILED"}")
        if (ok) claimed += intf
        return ok
    }

    /** UsbDevice lists every alternate setting as its own UsbInterface entry. */
    private fun findInterface(number: Int, alternate: Int): UsbInterface? =
        (0 until device.interfaceCount).map { device.getInterface(it) }
            .firstOrNull { it.id == number && it.alternateSetting == alternate }

    companion object {
        private const val TIMEOUT_MS = 1000
        /** How many XU selectors to try when scanning for undeclared vendor controls. */
        const val MAX_XU_SCAN = 32
    }
}
