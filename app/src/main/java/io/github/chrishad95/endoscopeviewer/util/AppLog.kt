package io.github.chrishad95.endoscopeviewer.util

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * App-wide log that is both sent to Logcat (tag "EndoDebug") and kept in memory so the debug
 * screen can show it and include it in the shared report.
 */
object AppLog {
    const val TAG = "EndoDebug"
    private const val MAX_LINES = 3000
    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines

    fun d(message: String) {
        Log.d(TAG, message)
        append(message)
    }

    fun w(message: String) {
        Log.w(TAG, message)
        append("WARN: $message")
    }

    fun clear() = _lines.update { emptyList() }

    private fun append(message: String) {
        val stamped = "${LocalTime.now().format(timeFormat)}  $message"
        _lines.update { (it + stamped).takeLast(MAX_LINES) }
    }
}
