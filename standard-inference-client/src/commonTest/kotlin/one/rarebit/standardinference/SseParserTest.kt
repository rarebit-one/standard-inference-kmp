package one.rarebit.standardinference

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SseParserTest {
    @Test
    fun parsesNamedMultiLineAndCommentLines() {
        val p = SseParser()
        val out = listOf(": hi", "event: state", "id: 7", "data: {\"a\":", "data:1}", "", "data: x", "")
            .mapNotNull { p.feed(it) }
        assertEquals(listOf(SseEvent("state", "{\"a\":\n1}", "7"), SseEvent("message", "x", "7")), out)
    }

    @Test
    fun blankLineWithoutDataDispatchesNothing() {
        val p = SseParser()
        assertNull(p.feed("event: ping"))
        assertNull(p.feed(""))
        assertEquals(SseEvent("message", "", null), listOf("data", "").mapNotNull { p.feed(it) }.single())
    }
}
