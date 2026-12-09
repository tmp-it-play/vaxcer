package io.vaxcer.web.mvc

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class StreamContentTypeTest {
    private val json = "application/json"
    private val sse = "text/event-stream"
    private val ndjson = "application/x-ndjson"
    private val offers = listOf(json, sse, ndjson)

    @Test
    fun `uses the default for absent headers and equal wildcard preferences`() {
        assertEquals(json, preferredStreamContentType(emptyList(), offers))
        assertEquals(json, preferredStreamContentType(listOf("*/*"), offers))
    }

    @Test
    fun `reads weights across field lines regardless of case or order`() {
        val accept = listOf("text/event-stream;q=0.5, application/json;q=0.3", "APPLICATION/X-NDJSON;Q=0.9")
        assertEquals(ndjson, preferredStreamContentType(accept, offers))
        assertEquals(ndjson, preferredStreamContentType(accept.reversed(), offers))
        assertEquals(json, preferredStreamContentType(listOf("application/json, text/event-stream;q=0"), offers))
    }

    @Test
    fun `uses the most specific range to determine each offer's weight`() {
        assertEquals(ndjson, preferredStreamContentType(listOf("application/json;q=0, application/*, */*;q=0.5"), offers))
        assertEquals(sse, preferredStreamContentType(listOf("application/*;q=0, */*"), offers))
        assertEquals(ndjson, preferredStreamContentType(listOf("*/*, application/x-ndjson"), offers))
    }

    @Test
    fun `matches media parameters including quoted delimiters`() {
        val text = "text/plain; charset=UTF-8"
        assertEquals(sse, preferredStreamContentType(listOf("text/*, text/plain;charset=utf-8;q=0"), listOf(text, sse)))
        val csv = "text/csv;profile=\"a,b;c\""
        assertEquals(csv, preferredStreamContentType(listOf(csv), listOf(csv)))
        assertNull(preferredStreamContentType(listOf(csv), listOf("text/csv")))
    }

    @Test
    fun `rejects unsupported ranges and offers with zero or invalid weights`() {
        assertNull(preferredStreamContentType(listOf(""), offers))
        assertNull(preferredStreamContentType(listOf("application/xml, image/*"), offers))
        assertNull(preferredStreamContentType(listOf("*/*;q=0"), offers))
        assertNull(preferredStreamContentType(listOf("text/event-stream;q=2, text/event-stream-extra"), listOf(sse)))
        assertNull(preferredStreamContentType(listOf("text/event-stream;q=0, */*"), listOf(sse)))
    }
}
