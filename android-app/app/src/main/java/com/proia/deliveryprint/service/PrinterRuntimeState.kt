package com.proia.deliveryprint.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class PrintLogEntry(
    val time: String,
    val message: String,
    val isError: Boolean = false
)

data class PrinterUiState(
    val status: String = "desconectado", // conectado, reconectando, desconectado, erro
    val isRunning: Boolean = false,
    val printCount: Int = 0,
    val logs: List<PrintLogEntry> = emptyList()
)

object PrinterRuntimeState {
    private val _state = MutableStateFlow(PrinterUiState())
    val state: StateFlow<PrinterUiState> = _state.asStateFlow()

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale("pt", "BR"))

    fun updateStatus(status: String, isRunning: Boolean) {
        _state.value = _state.value.copy(status = status, isRunning = isRunning)
    }

    fun recordPrintSuccess(message: String, incrementCounter: Boolean = true) {
        val current = _state.value
        val entry = PrintLogEntry(time = timeFormat.format(Date()), message = message, isError = false)
        val updatedLogs = (listOf(entry) + current.logs).take(30)
        _state.value = current.copy(
            printCount = if (incrementCounter) current.printCount + 1 else current.printCount,
            logs = updatedLogs
        )
    }

    fun recordLog(message: String, isError: Boolean = false) {
        val current = _state.value
        val entry = PrintLogEntry(time = timeFormat.format(Date()), message = message, isError = isError)
        val updatedLogs = (listOf(entry) + current.logs).take(30)
        _state.value = current.copy(logs = updatedLogs)
    }
}
