package com.vibed.sshdeck

import android.graphics.Color
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

enum class LogRole(val tint: Int) {
    AGENT(Color.rgb(192, 132, 252)),
    USER(Color.rgb(56, 189, 248)),
    SYSTEM(Color.rgb(148, 163, 184)),
    ERROR(Color.rgb(248, 113, 113)),
    OK(Color.rgb(52, 211, 153))
}

data class LogEntry(val time: String, val role: LogRole, val message: String) {
    fun styled(): CharSequence {
        val line = "[$time] [${role.name}] $message\n"
        return SpannableString(line).apply {
            setSpan(ForegroundColorSpan(role.tint), 0, line.indexOf(']') + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            val roleStart = line.indexOf("[${role.name}]")
            setSpan(ForegroundColorSpan(role.tint), roleStart, roleStart + role.name.length + 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }
}

object LogBus {
    private val entries = CopyOnWriteArrayList<LogEntry>()
    private val _events = MutableSharedFlow<LogEntry>(extraBufferCapacity = 128)
    val events = _events.asSharedFlow()
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun post(role: LogRole, message: String) {
        val entry = LogEntry(clock.format(Date()), role, message)
        entries.add(entry)
        while (entries.size > 500) entries.removeAt(0)
        _events.tryEmit(entry)
    }

    fun history(): List<LogEntry> = entries.toList()
}
