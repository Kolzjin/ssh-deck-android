package com.vibed.sshdeck

import java.util.concurrent.CopyOnWriteArrayList

object LogBus {
    data class Entry(val role: String, val text: String)

    private val listeners = CopyOnWriteArrayList<(Entry) -> Unit>()
    private val history = CopyOnWriteArrayList<Entry>()

    fun subscribe(replayHistory: Boolean = true, cb: (Entry) -> Unit) {
        listeners += cb
        if (replayHistory) {
            history.forEach(cb)
        }
    }

    fun unsubscribe(cb: (Entry) -> Unit) {
        listeners -= cb
    }

    fun emit(role: String, text: String) {
        val entry = Entry(role, text)
        history += entry
        if (history.size > 500) {
            history.removeAt(0)
        }
        listeners.forEach { it(entry) }
    }
}
