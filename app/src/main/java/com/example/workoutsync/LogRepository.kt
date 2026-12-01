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

    var inspectorMode: Boolean = false
    private var listener: ((String) -> Unit)? = null

    fun add(message: String) {
        val formattedMessage = "[${timeFormat.format(Date())}] $message"
        _logs.update { current -> (current + formattedMessage).takeLast(500) }
        listener?.invoke(getAll())
    }

    fun addLog(message: String) = add(message)

    fun getAll(): String = _logs.value.joinToString("\n")

    fun clear() {
        _logs.value = emptyList()
        listener?.invoke(getAll())
    }

    fun setListener(newListener: ((String) -> Unit)?) {
        listener = newListener
    }
}
