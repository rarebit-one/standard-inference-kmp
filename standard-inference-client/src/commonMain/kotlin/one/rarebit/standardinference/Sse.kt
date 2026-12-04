package one.rarebit.standardinference

import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readLine

/** One Server-Sent Event. [event] is `message` when the server named none. */
internal data class SseEvent(val event: String, val data: String, val id: String?)

/**
 * A minimal Server-Sent Events reader (the WHATWG parsing rules, without `retry`). Lines are
 * fed one at a time; a blank line dispatches the event built so far.
 */
internal class SseParser {
    private var event: String? = null
    private val data = StringBuilder()
    private var hasData = false
    private var id: String? = null

    fun feed(line: String): SseEvent? {
        if (line.isEmpty()) return dispatch()
        if (line.startsWith(':')) return null
        val colon = line.indexOf(':')
        val field = if (colon < 0) line else line.substring(0, colon)
        var value = if (colon < 0) "" else line.substring(colon + 1)
        if (value.startsWith(' ')) value = value.substring(1)
        when (field) {
            "event" -> event = value
            "data" -> {
                if (hasData) data.append('\n')
                data.append(value)
                hasData = true
            }
            "id" -> id = value
        }
        return null
    }

    private fun dispatch(): SseEvent? {
        val out = if (hasData) SseEvent(event ?: "message", data.toString(), id) else null
        event = null
        data.clear()
        hasData = false
        return out
    }
}

/** Reads events from [channel] until it ends, passing each to [onEvent]; stops early when it returns false. */
internal suspend fun readSse(channel: ByteReadChannel, onEvent: suspend (SseEvent) -> Boolean) {
    val parser = SseParser()
    while (true) {
        val line = channel.readLine() ?: break
        val ev = parser.feed(line) ?: continue
        if (!onEvent(ev)) return
    }
    parser.feed("")?.let { onEvent(it) }
}
