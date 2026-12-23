package com.vibed.sshdeck

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/** Who a console line belongs to. The colour is applied by the UI. */
enum class LogRole(val label: String, val argb: Int) {
    AGENT("AGENT", 0xFFB794F6.toInt()),   // purple
    USER("USER", 0xFF38BDF8.toInt()),     // sky blue
    SYSTEM("SYSTEM", 0xFF94A3B8.toInt()), // slate
    ERROR("ERROR", 0xFFF87171.toInt()),   // red
    OK("OK", 0xFF34D399.toInt())          // emerald
}

data class LogLine(val timeMs: Long, val role: LogRole, val text: String)

/**
 * Process-wide log stream. Live lines come through [lines]; [snapshot] returns the recent history so a freshly
 * created screen (rotation, reopened activity) can replay what it missed.
 */
object LogBus {
    private const val MAX_HISTORY = 1500

    private val lock = Any()
    private val history = ArrayDeque<LogLine>()
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val flow = MutableSharedFlow<LogLine>(
        replay = 0,
        extraBufferCapacity = 512,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    val lines: SharedFlow<LogLine> = flow.asSharedFlow()

    fun log(role: LogRole, text: String) {
        val clean = text.trimEnd()
        if (clean.isEmpty()) return
        val line = LogLine(System.currentTimeMillis(), role, clean)
        synchronized(lock) {
            history.addLast(line)
            while (history.size > MAX_HISTORY) {
                history.removeFirst()
            }
        }
        flow.tryEmit(line)
    }

    fun agent(text: String) = log(LogRole.AGENT, text)
    fun user(text: String) = log(LogRole.USER, text)
    fun system(text: String) = log(LogRole.SYSTEM, text)
    fun error(text: String) = log(LogRole.ERROR, text)
    fun ok(text: String) = log(LogRole.OK, text)

    fun snapshot(): List<LogLine> = synchronized(lock) { history.toList() }

    fun clear() {
        synchronized(lock) { history.clear() }
    }

    fun format(line: LogLine): String {
        val time = synchronized(timeFormat) { timeFormat.format(Date(line.timeMs)) }
        return time + " [" + line.role.label + "] " + line.text
    }
}
