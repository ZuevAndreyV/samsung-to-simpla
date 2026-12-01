package com.example.workoutsync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object LogRepository {
    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    fun addLog(message: String) {
        val timestamp = timeFormat.format(Date())
        val formattedMessage = "[$timestamp] $message"
        _logs.update { current ->
            (current + formattedMessage).takeLast(500)
        }
    }

    fun clear() {
        _logs.value = emptyList()
    }
}
