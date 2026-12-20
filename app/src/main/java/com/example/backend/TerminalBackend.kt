package com.example.backend

import kotlinx.coroutines.flow.Flow

enum class BackendStatus {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    BACKGROUND_JOB_RUNNING,
    CLOSED,
    ERROR
}

sealed interface TerminalEvent {
    data class Output(val text: String) : TerminalEvent
    data object ClearScreen : TerminalEvent
    data class PromptState(val cwd: String, val inputBuffer: String, val cursorIndex: Int) : TerminalEvent
    data class BackgroundJobChanged(val hasRunningJob: Boolean, val jobLabel: String? = null) : TerminalEvent
    data class StatusChanged(val status: BackendStatus) : TerminalEvent
}

interface TerminalBackend {
    val outputFlow: Flow<ByteArray>
    suspend fun connect()
    suspend fun write(bytes: ByteArray)
    suspend fun resize(cols: Int, rows: Int)
    suspend fun close()
    fun getStatus(): BackendStatus
}
