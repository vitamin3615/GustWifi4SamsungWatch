package io.github.portalrelay.wear

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque
import java.util.Locale

object PortalLogger {
    private const val TAG = "PortalRelayWear"
    private const val MAX_LINES = 80
    private val fmt: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)
    private val lock = Any()
    private val buffer = ArrayDeque<String>(MAX_LINES)

    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    fun log(msg: String) {
        val ts = LocalTime.now().format(fmt)
        val line = "$ts $msg"
        Log.i(TAG, msg)
        synchronized(lock) {
            if (buffer.size >= MAX_LINES) buffer.removeFirst()
            buffer.addLast(line)
            _lines.value = buffer.toList()
        }
    }

    fun warn(msg: String, tr: Throwable? = null) {
        val ts = LocalTime.now().format(fmt)
        val full = if (tr != null) "$msg: ${tr.javaClass.simpleName}: ${tr.message}" else msg
        Log.w(TAG, full, tr)
        synchronized(lock) {
            if (buffer.size >= MAX_LINES) buffer.removeFirst()
            buffer.addLast("$ts ! $full")
            _lines.value = buffer.toList()
        }
    }
}
