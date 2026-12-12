package com.vpnaggregator.client.util

import android.os.Handler
import android.os.Looper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

object LogStore {
    private const val MAX_LINES = 250
    private val lines = ArrayDeque<String>(MAX_LINES)
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    @Synchronized
    fun log(message: String) {
        val ts = fmt.format(Date())
        val line = "[$ts] $message"
        if (lines.size >= MAX_LINES) {
            lines.removeFirst()
        }
        lines.addLast(line)
        notifyListeners()
    }

    @Synchronized
    fun clear() {
        lines.clear()
        notifyListeners()
    }

    @Synchronized
    fun snapshot(): String {
        if (lines.isEmpty()) return "Лог пуст"
        return lines.joinToString("\n")
    }

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyListeners() {
        val snapshotListeners = listeners.toList()
        mainHandler.post {
            for (l in snapshotListeners) {
                try {
                    l()
                } catch (_: Throwable) {
                }
            }
        }
    }
}
