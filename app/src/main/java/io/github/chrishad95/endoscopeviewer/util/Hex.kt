package io.github.chrishad95.endoscopeviewer.util

/** Small helpers for showing and parsing USB bytes. */
object Hex {

    fun of(bytes: ByteArray?, offset: Int = 0, length: Int = bytes?.size ?: 0): String {
        if (bytes == null) return "-"
        val end = minOf(bytes.size, offset + length)
        return (offset until end).joinToString(" ") { "%02X".format(bytes[it].toInt() and 0xFF) }
    }

    fun byte(v: Int) = "0x%02X".format(v and 0xFF)
    fun word(v: Int) = "0x%04X".format(v and 0xFFFF)

    /** Parses "01 0a ff", "010aff" or "0x01,0x0A" into bytes. Returns null if malformed. */
    fun parseBytes(text: String): ByteArray? {
        val clean = text.replace("0x", "", ignoreCase = true)
            .replace(Regex("[\\s,:]"), "")
        if (clean.isEmpty()) return ByteArray(0)
        if (clean.length % 2 != 0 || !clean.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return null
        return ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    /** Parses one hex number such as "a1", "0xA1" or "0100". */
    fun parseInt(text: String): Int? =
        text.trim().removePrefix("0x").removePrefix("0X").toIntOrNull(16)

    /** Reads a little-endian unsigned integer of 1 to 4 bytes (USB is little-endian). */
    fun le(bytes: ByteArray, offset: Int, size: Int): Long {
        var v = 0L
        for (i in 0 until size) {
            if (offset + i >= bytes.size) break
            v = v or ((bytes[offset + i].toLong() and 0xFF) shl (8 * i))
        }
        return v
    }

    /** Writes [value] as [size] little-endian bytes (two's complement for negative values). */
    fun toLe(value: Long, size: Int): ByteArray = ByteArray(size) { (value shr (8 * it)).toByte() }

    /** "01 00 (u=1 s=1)" style rendering of a control value. */
    fun value(bytes: ByteArray?): String {
        if (bytes == null) return "-"
        if (bytes.isEmpty() || bytes.size > 4) return of(bytes)
        val u = le(bytes, 0, bytes.size)
        val bits = bytes.size * 8
        val s = if (u >= (1L shl (bits - 1))) u - (1L shl bits) else u
        return if (u == s) "${of(bytes)} ($u)" else "${of(bytes)} (u=$u s=$s)"
    }

    /**
     * Formats a 16-byte UVC GUID. The first three fields are stored little-endian on the wire
     * (Microsoft GUID layout), so the text form differs from the raw byte order.
     */
    fun guid(b: ByteArray, o: Int): String {
        if (o + 16 > b.size) return "?"
        fun h(i: Int) = "%02X".format(b[o + i].toInt() and 0xFF)
        return "{" + h(3) + h(2) + h(1) + h(0) + "-" + h(5) + h(4) + "-" + h(7) + h(6) + "-" +
            h(8) + h(9) + "-" + (10..15).joinToString("") { h(it) } + "}"
    }
}
