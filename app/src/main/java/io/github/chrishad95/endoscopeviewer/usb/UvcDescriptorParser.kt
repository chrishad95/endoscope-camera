package io.github.chrishad95.endoscopeviewer.usb

import io.github.chrishad95.endoscopeviewer.util.Hex

enum class UnitKind(val label: String) {
    CAMERA_TERMINAL("Camera Terminal"),
    INPUT_TERMINAL("Input Terminal"),
    OUTPUT_TERMINAL("Output Terminal"),
    SELECTOR_UNIT("Selector Unit"),
    PROCESSING_UNIT("Processing Unit"),
    EXTENSION_UNIT("Extension Unit"),
    ENCODING_UNIT("Encoding Unit"),
}

/** A terminal or unit from the Video Control interface. [id] is used in wIndex of requests. */
class UvcUnit(
    val kind: UnitKind,
    val id: Int,
    /** Bitmap of supported controls; bit n set means control n is available. */
    val bmControls: Long,
    val controlSize: Int,
    val guid: String? = null,
    val guidRaw: String? = null,
    val numControls: Int = 0,
)

class UvcFrame(val index: Int, val width: Int, val height: Int, val defaultInterval: Long, val intervals: List<Long>)

class UvcFormat(val index: Int, val type: String, val frames: MutableList<UvcFrame> = mutableListOf())

class UvcEndpoint(val address: Int, val attributes: Int, val maxPacketSize: Int) {
    val isIn get() = address and 0x80 != 0
    val transferType get() = when (attributes and 0x03) { 0 -> "control"; 1 -> "isochronous"; 2 -> "bulk"; else -> "interrupt" }
    /** Bytes per (micro)frame: high-speed isochronous endpoints may do up to 3 transactions. */
    val bandwidth get() = (maxPacketSize and 0x7FF) * (1 + ((maxPacketSize shr 11) and 0x3))
}

class UvcAltSetting(
    val interfaceNumber: Int,
    val alternateSetting: Int,
    val interfaceClass: Int,
    val interfaceSubclass: Int,
    val endpoints: MutableList<UvcEndpoint> = mutableListOf(),
)

class UvcInfo(
    val vendorId: Int,
    val productId: Int,
    val bcdUvc: Int,
    val maxPowerMa: Int,
    val controlInterface: Int?,
    val units: List<UvcUnit>,
    val formats: List<UvcFormat>,
    val altSettings: List<UvcAltSetting>,
    /** Human-readable description of every descriptor, for the log and the report. */
    val dump: List<String>,
) {
    val streamingInterfaces: List<Int>
        get() = altSettings.filter { it.interfaceClass == Uvc.CLASS_VIDEO && it.interfaceSubclass == Uvc.SUBCLASS_STREAMING }
            .map { it.interfaceNumber }.distinct()
}

/**
 * Parses the raw bytes from UsbDeviceConnection.getRawDescriptors(): the device descriptor
 * followed by the active configuration descriptor and everything inside it.
 *
 * Every descriptor starts with bLength and bDescriptorType, so we walk them one by one. UVC
 * class-specific descriptors use type 0x24 (CS_INTERFACE) and are interpreted according to
 * the interface (Video Control or Video Streaming) they follow.
 */
object UvcDescriptorParser {

    fun parse(raw: ByteArray): UvcInfo {
        val out = mutableListOf<String>()
        val units = mutableListOf<UvcUnit>()
        val formats = mutableListOf<UvcFormat>()
        val alts = mutableListOf<UvcAltSetting>()
        var vid = 0; var pid = 0; var bcdUvc = 0; var maxPower = 0
        var vcInterface: Int? = null
        var currentAlt: UvcAltSetting? = null
        var highSpeedOrBetter = true

        var i = 0
        while (i + 2 <= raw.size) {
            val len = raw[i].toInt() and 0xFF
            val type = raw[i + 1].toInt() and 0xFF
            if (len < 2 || i + len > raw.size) {
                out += "!! Truncated/invalid descriptor at offset $i (bLength=$len), stopping"
                break
            }
            val d = raw.copyOfRange(i, i + len)
            fun u8(o: Int) = if (o < d.size) d[o].toInt() and 0xFF else 0
            fun u16(o: Int) = Hex.le(d, o, 2).toInt()

            when (type) {
                0x01 -> { // DEVICE
                    vid = u16(8); pid = u16(10)
                    highSpeedOrBetter = u16(2) >= 0x0200
                    out += "DEVICE  USB ${bcd(u16(2))}  class=${Hex.byte(u8(4))}/${Hex.byte(u8(5))}/${Hex.byte(u8(6))}" +
                        "  VID=${Hex.word(vid)} PID=${Hex.word(pid)}  bcdDevice=${bcd(u16(12))}  maxPacket0=${u8(7)}"
                }
                0x02 -> { // CONFIGURATION
                    // bMaxPower is in 2 mA units for USB 2.0 (8 mA for SuperSpeed; rare on endoscopes).
                    maxPower = u8(8) * 2
                    out += "CONFIG  value=${u8(5)}  interfaces=${u8(4)}  attributes=${Hex.byte(u8(7))}" +
                        "  maxPower=${maxPower} mA (declared)"
                }
                0x0B -> out += "  IAD  firstInterface=${u8(2)} count=${u8(3)} class=${Hex.byte(u8(4))}/${Hex.byte(u8(5))}"
                0x04 -> { // INTERFACE
                    val alt = UvcAltSetting(u8(2), u8(3), u8(5), u8(6))
                    alts += alt
                    currentAlt = alt
                    val role = when {
                        alt.interfaceClass == Uvc.CLASS_VIDEO && alt.interfaceSubclass == Uvc.SUBCLASS_CONTROL -> "VIDEO CONTROL"
                        alt.interfaceClass == Uvc.CLASS_VIDEO && alt.interfaceSubclass == Uvc.SUBCLASS_STREAMING -> "VIDEO STREAMING"
                        alt.interfaceClass == 0x01 -> "AUDIO"
                        alt.interfaceClass == 0x03 -> "HID (often buttons on the cable)"
                        alt.interfaceClass == 0xFF -> "VENDOR-SPECIFIC"
                        else -> "class ${Hex.byte(alt.interfaceClass)}"
                    }
                    if (alt.interfaceClass == Uvc.CLASS_VIDEO && alt.interfaceSubclass == Uvc.SUBCLASS_CONTROL) {
                        vcInterface = alt.interfaceNumber
                    }
                    out += "  INTERFACE #${alt.interfaceNumber} alt ${alt.alternateSetting}  $role" +
                        "  subclass=${Hex.byte(alt.interfaceSubclass)} protocol=${Hex.byte(u8(7))} endpoints=${u8(4)}"
                }
                0x05 -> { // ENDPOINT
                    val ep = UvcEndpoint(u8(2), u8(3), u16(4))
                    currentAlt?.endpoints?.add(ep)
                    val bw = if (highSpeedOrBetter) ep.bandwidth else ep.maxPacketSize
                    out += "    ENDPOINT ${Hex.byte(ep.address)} ${if (ep.isIn) "IN" else "OUT"} ${ep.transferType}" +
                        "  wMaxPacketSize=${Hex.word(ep.maxPacketSize)} ($bw bytes/interval)  interval=${u8(6)}"
                }
                0x24 -> { // CS_INTERFACE: meaning depends on the interface it belongs to
                    val alt = currentAlt
                    when {
                        alt?.interfaceClass == Uvc.CLASS_VIDEO && alt.interfaceSubclass == Uvc.SUBCLASS_CONTROL ->
                            parseVideoControl(d, out, units) { bcdUvc = it }
                        alt?.interfaceClass == Uvc.CLASS_VIDEO && alt.interfaceSubclass == Uvc.SUBCLASS_STREAMING ->
                            parseVideoStreaming(d, out, formats)
                        else -> out += "    CS_INTERFACE (non-video) ${Hex.of(d)}"
                    }
                }
                0x25 -> out += "      CS_ENDPOINT ${Hex.of(d)}"
                else -> out += "  descriptor type ${Hex.byte(type)}: ${Hex.of(d)}"
            }
            i += len
        }
        return UvcInfo(vid, pid, bcdUvc, maxPower, vcInterface, units, formats, alts, out)
    }

    private fun parseVideoControl(d: ByteArray, out: MutableList<String>, units: MutableList<UvcUnit>, setBcd: (Int) -> Unit) {
        fun u8(o: Int) = if (o < d.size) d[o].toInt() and 0xFF else 0
        fun u16(o: Int) = Hex.le(d, o, 2).toInt()
        fun bitmap(offset: Int, size: Int) = Hex.le(d, offset, minOf(size, 8))

        when (u8(2)) {
            0x01 -> { // VC_HEADER
                setBcd(u16(3))
                out += "    VC_HEADER  UVC ${bcd(u16(3))}  clock=${Hex.le(d, 7, 4)} Hz"
            }
            0x02 -> { // INPUT_TERMINAL
                val id = u8(3)
                val termType = u16(4)
                if (termType == Uvc.ITT_CAMERA && d.size >= 15) {
                    val size = u8(14)
                    val bm = bitmap(15, size)
                    units += UvcUnit(UnitKind.CAMERA_TERMINAL, id, bm, size)
                    out += "    CAMERA_TERMINAL id=$id  bmControls=${Hex.of(d, 15, size)}  -> ${names(bm, UvcControlTables.CAMERA_TERMINAL)}"
                } else {
                    units += UvcUnit(UnitKind.INPUT_TERMINAL, id, 0, 0)
                    out += "    INPUT_TERMINAL id=$id type=${Hex.word(termType)}"
                }
            }
            0x03 -> {
                units += UvcUnit(UnitKind.OUTPUT_TERMINAL, u8(3), 0, 0)
                out += "    OUTPUT_TERMINAL id=${u8(3)} type=${Hex.word(u16(4))} source=${u8(7)}"
            }
            0x04 -> {
                units += UvcUnit(UnitKind.SELECTOR_UNIT, u8(3), 0, 0)
                out += "    SELECTOR_UNIT id=${u8(3)} inputs=${u8(4)}"
            }
            0x05 -> { // PROCESSING_UNIT
                val size = u8(7)
                val bm = bitmap(8, size)
                units += UvcUnit(UnitKind.PROCESSING_UNIT, u8(3), bm, size)
                out += "    PROCESSING_UNIT id=${u8(3)} source=${u8(4)}  bmControls=${Hex.of(d, 8, size)}" +
                    "  -> ${names(bm, UvcControlTables.PROCESSING_UNIT)}"
            }
            0x06 -> { // EXTENSION_UNIT: vendor-defined controls, a likely home for an LED command
                val id = u8(3)
                val numControls = u8(20)
                val pins = u8(21)
                val sizeOffset = 22 + pins
                val size = u8(sizeOffset)
                val bm = bitmap(sizeOffset + 1, size)
                val guid = Hex.guid(d, 4)
                units += UvcUnit(UnitKind.EXTENSION_UNIT, id, bm, size, guid, Hex.of(d, 4, 16), numControls)
                val declared = (0 until size * 8).filter { (bm shr it) and 1L == 1L }.map { it + 1 }
                out += "    EXTENSION_UNIT id=$id  guid=$guid  numControls=$numControls" +
                    "  bmControls=${Hex.of(d, sizeOffset + 1, size)}  selectors=$declared"
                out += "      guid raw bytes: ${Hex.of(d, 4, 16)}"
            }
            0x07 -> {
                units += UvcUnit(UnitKind.ENCODING_UNIT, u8(3), 0, 0)
                out += "    ENCODING_UNIT id=${u8(3)} ${Hex.of(d)}"
            }
            else -> out += "    VC subtype ${Hex.byte(u8(2))}: ${Hex.of(d)}"
        }
    }

    private fun parseVideoStreaming(d: ByteArray, out: MutableList<String>, formats: MutableList<UvcFormat>) {
        fun u8(o: Int) = if (o < d.size) d[o].toInt() and 0xFF else 0
        fun u16(o: Int) = Hex.le(d, o, 2).toInt()
        fun u32(o: Int) = Hex.le(d, o, 4)

        when (val subtype = u8(2)) {
            0x01 -> out += "    VS_INPUT_HEADER formats=${u8(3)} endpoint=${Hex.byte(u8(6))}"
            0x04, 0x06, 0x10 -> { // FORMAT_UNCOMPRESSED / FORMAT_MJPEG / FORMAT_FRAME_BASED
                val name = when (subtype) {
                    0x06 -> "MJPEG"
                    // Uncompressed/frame-based formats start their GUID with a FourCC such as "YUY2" or "H264".
                    else -> d.copyOfRange(5, minOf(9, d.size)).map { it.toInt().toChar() }
                        .joinToString("").filter { it.isLetterOrDigit() }.ifEmpty { "GUID ${Hex.guid(d, 5)}" }
                }
                formats += UvcFormat(u8(3), name)
                out += "    FORMAT #${u8(3)} $name  frames=${u8(4)}"
            }
            0x05, 0x07, 0x11 -> { // FRAME_UNCOMPRESSED / FRAME_MJPEG / FRAME_FRAME_BASED
                val w = u16(5); val h = u16(7)
                val frameBased = subtype == 0x11
                val defInterval = if (frameBased) u32(17) else u32(21)
                val intervalType = if (frameBased) u8(21) else u8(25)
                val first = 26
                val intervals = if (intervalType == 0) {
                    listOf(u32(first), u32(first + 4)) // continuous: min, max (step ignored)
                } else {
                    (0 until intervalType).map { u32(first + it * 4) }
                }
                formats.lastOrNull()?.frames?.add(UvcFrame(u8(3), w, h, defInterval, intervals))
                out += "      FRAME #${u8(3)} ${w}x$h  default ${fps(defInterval)}  " +
                    (if (intervalType == 0) "continuous " else "") + intervals.joinToString(", ") { fps(it) }
            }
            0x03 -> out += "    STILL_IMAGE_FRAME ${Hex.of(d)}"
            0x0D -> out += "    COLORFORMAT primaries=${u8(3)} transfer=${u8(4)} matrix=${u8(5)}"
            else -> out += "    VS subtype ${Hex.byte(subtype)}: ${Hex.of(d)}"
        }
    }

    /** Frame intervals are in 100 ns units. */
    private fun fps(interval100ns: Long) =
        if (interval100ns <= 0) "?" else "%.1f fps".format(10_000_000.0 / interval100ns)

    private fun bcd(v: Int) = "%x.%02x".format(v shr 8, v and 0xFF)

    private fun names(bm: Long, table: List<ControlDef>): String {
        val known = table.filter { (bm shr it.bit) and 1L == 1L }.map { it.name }
        val knownBits = table.map { it.bit }.toSet()
        val unknown = (0 until 64).filter { (bm shr it) and 1L == 1L && it !in knownBits }
        return (known + unknown.map { "bit$it(?)" }).ifEmpty { listOf("none") }.joinToString(", ")
    }
}
