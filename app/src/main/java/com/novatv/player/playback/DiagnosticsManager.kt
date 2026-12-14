package com.novatv.player.playback

data class DiagnosticEvent(
    val timestampMs: Long,
    val type: String,
    val message: String
)

class DiagnosticsManager {
    private val events = ArrayList<DiagnosticEvent>()
    private val lock = Any()

    fun record(type: String, message: String) {
        synchronized(lock) {
            events.add(DiagnosticEvent(System.currentTimeMillis(), type, message))
            if (events.size > 500) events.removeAt(0)
        }
    }

    fun snapshot(): List<DiagnosticEvent> = synchronized(lock) { events.toList() }

    fun clear() = synchronized(lock) { events.clear() }

    fun summary(): String = synchronized(lock) {
        val counts = events.groupingBy { it.type }.eachCount()
        counts.entries.joinToString(" ") { "${it.key}=${it.value}" }
    }

}
