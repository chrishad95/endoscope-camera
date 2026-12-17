package io.github.chrishad95.endoscopeviewer.usb

/** Values from the USB Video Class 1.1 / 1.5 specifications that the debug tools need. */
object Uvc {
    const val CLASS_VIDEO = 0x0E
    const val SUBCLASS_CONTROL = 0x01
    const val SUBCLASS_STREAMING = 0x02

    // bmRequestType for class-specific requests addressed to an interface (or a unit inside it).
    const val REQ_TYPE_SET = 0x21 // host-to-device | class | interface
    const val REQ_TYPE_GET = 0xA1 // device-to-host | class | interface

    // bRequest codes.
    const val SET_CUR = 0x01
    const val GET_CUR = 0x81
    const val GET_MIN = 0x82
    const val GET_MAX = 0x83
    const val GET_RES = 0x84
    const val GET_LEN = 0x85
    const val GET_INFO = 0x86
    const val GET_DEF = 0x87

    // Video streaming interface control selectors.
    const val VS_PROBE_CONTROL = 0x01
    const val VS_COMMIT_CONTROL = 0x02

    // Terminal type of a camera sensor input terminal.
    const val ITT_CAMERA = 0x0201

    fun requestName(code: Int) = when (code) {
        SET_CUR -> "SET_CUR"; GET_CUR -> "GET_CUR"; GET_MIN -> "GET_MIN"; GET_MAX -> "GET_MAX"
        GET_RES -> "GET_RES"; GET_LEN -> "GET_LEN"; GET_INFO -> "GET_INFO"; GET_DEF -> "GET_DEF"
        else -> "0x%02X".format(code)
    }

    /** Decodes the GET_INFO capability byte. */
    fun infoText(info: Int?): String {
        if (info == null) return "info=?"
        val flags = buildList {
            if (info and 0x01 != 0) add("GET")
            if (info and 0x02 != 0) add("SET")
            if (info and 0x04 != 0) add("disabled-by-auto")
            if (info and 0x08 != 0) add("autoupdate")
            if (info and 0x10 != 0) add("async")
        }
        return "info=${"0x%02X".format(info)} [${flags.joinToString(",")}]"
    }
}

/** A standard control: [bit] is its position in the unit's bmControls bitmap. */
data class ControlDef(val bit: Int, val selector: Int, val name: String, val size: Int)

object UvcControlTables {

    /** Camera Terminal controls (UVC 1.5 table 3-6 / A.9.4). */
    val CAMERA_TERMINAL = listOf(
        ControlDef(0, 0x01, "Scanning Mode", 1),
        ControlDef(1, 0x02, "Auto-Exposure Mode", 1),
        ControlDef(2, 0x03, "Auto-Exposure Priority", 1),
        ControlDef(3, 0x04, "Exposure Time (Absolute)", 4),
        ControlDef(4, 0x05, "Exposure Time (Relative)", 1),
        ControlDef(5, 0x06, "Focus (Absolute)", 2),
        ControlDef(6, 0x07, "Focus (Relative)", 2),
        ControlDef(7, 0x09, "Iris (Absolute)", 2),
        ControlDef(8, 0x0A, "Iris (Relative)", 1),
        ControlDef(9, 0x0B, "Zoom (Absolute)", 2),
        ControlDef(10, 0x0C, "Zoom (Relative)", 3),
        ControlDef(11, 0x0D, "PanTilt (Absolute)", 8),
        ControlDef(12, 0x0E, "PanTilt (Relative)", 4),
        ControlDef(13, 0x0F, "Roll (Absolute)", 2),
        ControlDef(14, 0x10, "Roll (Relative)", 2),
        ControlDef(17, 0x08, "Focus, Auto", 1),
        ControlDef(18, 0x11, "Privacy", 1),
        ControlDef(19, 0x12, "Focus, Simple", 1),
    )

    /** Processing Unit controls (UVC 1.5 table 3-8 / A.9.5). */
    val PROCESSING_UNIT = listOf(
        ControlDef(0, 0x02, "Brightness", 2),
        ControlDef(1, 0x03, "Contrast", 2),
        ControlDef(2, 0x06, "Hue", 2),
        ControlDef(3, 0x07, "Saturation", 2),
        ControlDef(4, 0x08, "Sharpness", 2),
        ControlDef(5, 0x09, "Gamma", 2),
        ControlDef(6, 0x0A, "White Balance Temperature", 2),
        ControlDef(7, 0x0C, "White Balance Component", 4),
        ControlDef(8, 0x01, "Backlight Compensation", 2),
        ControlDef(9, 0x04, "Gain", 2),
        ControlDef(10, 0x05, "Power Line Frequency", 1),
        ControlDef(11, 0x10, "Hue, Auto", 1),
        ControlDef(12, 0x0B, "White Balance Temperature, Auto", 1),
        ControlDef(13, 0x0D, "White Balance Component, Auto", 1),
        ControlDef(14, 0x0E, "Digital Multiplier", 2),
        ControlDef(15, 0x0F, "Digital Multiplier Limit", 2),
        ControlDef(16, 0x11, "Analog Video Standard", 1),
        ControlDef(17, 0x12, "Analog Video Lock Status", 1),
        ControlDef(18, 0x13, "Contrast, Auto", 1),
    )
}
