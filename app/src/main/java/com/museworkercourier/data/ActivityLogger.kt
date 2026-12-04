package com.museworkercourier.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object ActivityLogger {
    private const val MAX_LINES = 50
    private val lock = Any()
    private val buffer = ArrayDeque<String>(MAX_LINES)
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    private val _accountStatusTick = MutableStateFlow(0)
    val accountStatusTick: StateFlow<Int> = _accountStatusTick.asStateFlow()

    fun notifyAccountStatusChanged() {
        _accountStatusTick.value = _accountStatusTick.value + 1
    }

    fun log(message: String) {
        val timestamp = synchronized(lock) { timeFormat.format(Date()) }
        val line = "[$timestamp] $message"
        synchronized(lock) {
            if (buffer.size >= MAX_LINES) {
                buffer.removeFirst()
            }
            buffer.addLast(line)
            _logs.value = buffer.toList()
        }
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            _logs.value = emptyList()
        }
    }
}
